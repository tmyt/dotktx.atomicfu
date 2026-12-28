/*
 * Copyright 2010-2024 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 *
 * Adapted from Kotlin 2.5.0's AtomicFU compiler plugin for DotKt.
 */
@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dotktx.atomicfu.compiler.common

import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.visitors.*
import org.jetbrains.kotlin.name.FqName

private val traceBase = FqName("kotlinx.atomicfu.TraceBase")
private val traceFactory = FqName("kotlinx.atomicfu.Trace")

// Adapted from the upstream trace statement removal. Restrict erasure to
// AtomicFU's TraceBase, not similarly named calls on other receivers.
internal fun IrStatement.isTraceCall(): Boolean {
    if (this !is IrCall || dispatchReceiver?.type?.classFqName != traceBase) return false
    val method = symbol.owner
    return method.parent == dispatchReceiver!!.type.classOrNull?.owner &&
        (method.name.asString() == "invoke" || method.name.asString() == "append")
}

internal fun IrExpression.isTraceArgument(): Boolean {
    if (this is IrGetObjectValue || this is IrGetValue) return true
    if (this !is IrCall) return false
    val method = symbol.owner
    return when (method.fqNameWhenAvailable) {
        traceFactory -> true
        FqName("kotlinx.atomicfu.named") -> arguments.first()?.isTraceArgument() == true
        else -> method.origin == IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR &&
            (dispatchReceiver == null || dispatchReceiver is IrGetValue || dispatchReceiver is IrGetObjectValue)
    }
}

internal fun IrProperty.isPrivateTrace(): Boolean {
    val field = backingField ?: return false
    val factory = field.initializer?.expression as? IrCall ?: return false
    return visibility == DescriptorVisibilities.PRIVATE && !isVar && !isDelegated &&
        getter?.origin == IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR &&
        field.type.classFqName == traceBase && factory.symbol.owner.fqNameWhenAvailable == traceFactory &&
        annotations.isEmpty() && field.annotations.isEmpty() && getter!!.annotations.isEmpty()
}

// Some trace values may still be needed (e.g. a factory left on the runtime
// path). Only discard declarations that no longer have any users.
internal fun removeUnusedTraces(module: IrModuleFragment, traces: MutableSet<IrProperty>) {
    if (traces.isEmpty()) return
    module.acceptChildrenVoid(object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) {
            when (element) {
                is IrSimpleFunction -> if (element.correspondingPropertySymbol?.owner in traces) return
                is IrFunctionAccessExpression -> traces.remove((element.symbol.owner as? IrSimpleFunction)?.correspondingPropertySymbol?.owner)
                is IrFieldAccessExpression -> traces.remove(element.symbol.owner.correspondingPropertySymbol?.owner)
                is IrPropertyReference -> traces.remove(element.symbol.owner)
                is IrRichPropertyReference -> traces.remove(element.reflectionTargetSymbol?.owner as? IrProperty)
                is IrFunctionReference -> traces.remove((element.symbol.owner as? IrSimpleFunction)?.correspondingPropertySymbol?.owner)
            }
            element.acceptChildrenVoid(this)
        }
    })
    for (trace in traces) (trace.parent as IrDeclarationContainer).declarations.remove(trace)
}
