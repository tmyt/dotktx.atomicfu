/*
 * Copyright 2010-2024 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 *
 * Adapted from Kotlin 2.5.0's AtomicFU compiler plugin for DotKt.
 */
@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dotktx.atomicfu.compiler

import dotktx.atomicfu.compiler.common.AbstractAtomicfuTransformer
import dotktx.atomicfu.compiler.common.AtomicHandler
import dotktx.atomicfu.compiler.common.AtomicKind
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.builders.declarations.addTypeParameter
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.builders.irAnnotation
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrSymbol
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.file
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

internal class AtomicfuDotKtIrTransformer(pluginContext: IrPluginContext) : AbstractAtomicfuTransformer(pluginContext) {
    private val symbols = DotKtAtomicSymbols(pluginContext)

    override fun createBuilder(symbol: IrSymbol, handler: AtomicHandler) = DotKtAtomicfuIrBuilder(symbols, symbol, handler)

    // Reuse the backing field at its initializer position. DotKt takes the
    // field address directly and applies volatile ordering at the call site.
    override fun createAtomicHandler(handler: AtomicHandler) {
        val field = handler.field
        if (handler.kind == AtomicKind.REF) symbols.bindReferences(field.file)
        val builder = createBuilder(field.symbol, handler)
        fun lowerFactory(expression: IrExpression): IrExpression {
            val factory = expression as IrFunctionAccessExpression
            return builder.storageInitializer(factory.arguments.first()!!).also { field.type = it.type }
        }
        field.initializer?.let { it.expression = lowerFactory(it.expression) }
        for (assignment in handler.initializations) assignment.value = lowerFactory(assignment.value)
        field.isFinal = handler.isArray
        if (field.isStatic && !handler.property.isDelegated) {
            handler.property.getter = null
            handler.property.isVar = !handler.isArray
        } else if (!field.isStatic) {
            field.correspondingPropertySymbol = null
        }
    }
}

internal class DotKtAtomicSymbols(val context: IrPluginContext) {
    private val finder = context.finderForBuiltins()
    private val atomics = FqName("kotlin.concurrent.atomics")
    private val clr = FqName("kotlin.clr")
    private val clrRef by lazy { finder.findClass(ClassId(clr, Name.identifier("ClrRef")))!! }
    val byRef by lazy { finder.findFunctions(CallableId(clr, Name.identifier("byref"))).single() }
    val objectRefType by lazy { clrRef.typeWith(context.irBuiltIns.anyNType) }
    private val intrinsics = mutableMapOf<String, IrSimpleFunctionSymbol>()

    fun intrinsic(name: String): IrSimpleFunctionSymbol = intrinsics.getOrPut(name) {
        finder.findFunctions(CallableId(atomics, Name.identifier(name))).single()
    }

    // DotKt 0.9.44 lacks the reference Volatile and Exchange bindings. Use
    // ClrRef for all four operations so array accesses can retain a managed
    // pointer. bir2cir substitutes the calls and strips these module-local stubs.
    fun bindReferences(file: IrFile) {
        if ("volatileReadRef" in intrinsics) return
        val builtIns = context.irBuiltIns
        val intrinsic = finder.findConstructors(ClassId(clr, Name.identifier("ClrIntrinsic"))).single()
        val todo = finder.findFunctions(CallableId(FqName("kotlin"), Name.identifier("TODO")))
            .single { it.owner.parameters.isEmpty() }

        fun bind(key: String, member: String, vararg values: String) {
            val function = context.irFactory.buildFun {
                name = Name.identifier("atomicfu\$$key")
                visibility = DescriptorVisibilities.INTERNAL
                returnType = builtIns.unitType
            }
            function.parent = file
            val builder = DeclarationIrBuilder(context, function.symbol)
            function.annotations += builder.irAnnotation(intrinsic).apply {
                arguments[0] = builder.irString("System.Threading.$member")
            }
            // Volatile has only generic overloads for references. Interlocked
            // has non-generic overloads taking System.Object by reference.
            val slot = if (member.startsWith("Volatile.")) {
                function.addTypeParameter("T", builtIns.anyNType).defaultType
            } else builtIns.anyNType
            if (member != "Volatile.Write") function.returnType = slot
            function.addValueParameter("location", clrRef.typeWith(slot))
            for (value in values) function.addValueParameter(value, slot)
            function.body = builder.irBlockBody { +irCall(todo) }
            file.declarations.add(function)
            intrinsics[key] = function.symbol
        }
        bind("volatileReadRef", "Volatile.Read")
        bind("volatileWriteRef", "Volatile.Write", "value")
        bind("interlockedExchangeRef", "Interlocked.Exchange", "value")
        bind("interlockedCompareExchangeRef", "Interlocked.CompareExchange", "value", "comparand")
    }
}
