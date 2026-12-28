/*
 * Copyright 2010-2024 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 *
 * Adapted from Kotlin 2.5.0's AtomicFU compiler plugin for DotKt.
 */
@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dotktx.atomicfu.compiler

import dotktx.atomicfu.compiler.common.*
import org.jetbrains.kotlin.ir.builders.*
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.symbols.IrSymbol
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.constructors
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.getSimpleFunction
import org.jetbrains.kotlin.ir.util.getPropertyGetter

internal class DotKtAtomicfuIrBuilder(
    private val atomicfuSymbols: DotKtAtomicSymbols,
    symbol: IrSymbol,
    handler: AtomicHandler
) : AbstractAtomicfuIrBuilder(atomicfuSymbols.context, symbol, handler) {
    private val builtIns = pluginContext.irBuiltIns
    private val field = handler.field
    private val storageType = when (handler.kind) {
        AtomicKind.REF -> builtIns.anyNType
        AtomicKind.BOOLEAN -> builtIns.intType
        else -> handler.valueType
    }

    fun storageInitializer(initial: IrExpression): IrExpression {
        if (!handler.isArray) return encode(initial)
        if (handler.kind == AtomicKind.REF) {
            return irCall(builtIns.arrayOfNulls).apply {
                typeArguments[0] = builtIns.anyType
                type = builtIns.arrayClass.typeWith(builtIns.anyNType)
                arguments[0] = initial
            }
        }
        val array = if (storageType.isLong()) builtIns.longArray else builtIns.intArray
        return irCallConstructor(array.constructors.single { it.owner.parameters.size == 1 }, emptyList()).apply {
            arguments[0] = initial
        }
    }

    private fun encode(value: IrExpression): IrExpression = when (handler.kind) {
        AtomicKind.BOOLEAN -> irIfThenElse(builtIns.intType, value, irInt(1), irInt(0))
        AtomicKind.REF -> irImplicitCast(value, builtIns.anyNType)
        else -> value
    }

    private fun decode(value: IrExpression): IrExpression = when (handler.kind) {
        AtomicKind.BOOLEAN -> irEquals(value, irInt(1))
        AtomicKind.REF -> irImplicitCast(value, handler.valueType)
        else -> value
    }

    private fun literal(n: Int) = if (storageType.isInt()) irInt(n) else irLong(n.toLong())

    // byref and @ClrRefArgument need the actual location. DotKt turns the field/element
    // expression into ldflda, ldsflda or ldelema at the intrinsic call.
    private fun location(access: AtomicAccess): IrExpression {
        val storage = irGetField(access.owner, field)
        val index = access.index ?: return storage
        return irCall(field.type.classOrNull!!.getSimpleFunction("get")!!).apply {
            type = storageType
            arguments[0] = storage
            arguments[1] = index
        }
    }

    private fun intrinsic(name: String, access: AtomicAccess, vararg values: IrExpression): IrExpression {
        val suffix = when (handler.kind) {
            AtomicKind.REF -> "Ref"
            AtomicKind.LONG -> "Long"
            else -> "Int"
        }
        val call = irCall(atomicfuSymbols.intrinsic(name + suffix)).apply {
            // Volatile.Read<T> and Write<T> always operate on the object slot,
            // including when the source property has a narrower type.
            if (typeArguments.isNotEmpty()) {
                typeArguments[0] = storageType
                if (name == "volatileRead") type = storageType
            }
            values.forEachIndexed { index, value -> arguments[index + 1] = value }
        }
        val location = location(access)
        if (handler.kind != AtomicKind.REF) return call.apply { arguments[0] = location }
        val address = irCall(atomicfuSymbols.byRef).apply {
            typeArguments[0] = storageType
            type = atomicfuSymbols.objectRefType
            arguments[0] = location
        }
        if (!handler.isArray) return call.apply { arguments[0] = address }
        // This array is always our private object[]. Retain the actual element
        // address so DotKt doesn't stage a projected array for every operation.
        return irBlock(resultType = call.type) {
            call.arguments[0] = irGet(irTemporary(address))
            +call
        }
    }

    private fun subtract(left: IrExpression, right: IrExpression): IrExpression {
        val minus = storageType.classOrNull!!.functions.single {
            it.owner.name.asString() == "minus" && it.owner.parameters.last().type == storageType
        }
        return irCallOp(minus, storageType, left, right)
    }

    private fun IrStatementsBuilder<*>.save(access: AtomicAccess): () -> AtomicAccess {
        val owner = access.owner?.let { irTemporary(it) }
        val index = access.index?.let { irTemporary(it) }
        return { AtomicAccess(owner?.let { irGet(it) }, index?.let { irGet(it) }) }
    }

    override fun invokeFunctionOnAtomicHandler(
        receiver: AtomicAccess,
        functionName: String,
        valueArguments: List<IrExpression?>
    ): IrExpression {
        fun argument() = valueArguments.first()!!
        val reference = handler.kind == AtomicKind.REF
        return when (functionName) {
            "<get-size>" -> irCall(field.type.classOrNull!!.getPropertyGetter("size")!!).apply {
                arguments[0] = irGetField(receiver.owner, field)
            }
            "get", "<get-value>" -> decode(intrinsic("volatileRead", receiver))
            "<set-value>", "lazySet" -> intrinsic("volatileWrite", receiver, encode(argument()))
            "getAndSet" -> decode(intrinsic("interlockedExchange", receiver, encode(argument())))
            "compareAndSet" -> irBlock(resultType = builtIns.booleanType) {
                // CompareExchange takes update before expected. Evaluate each source argument once.
                val saved = save(receiver)
                val expected = irTemporary(encode(argument()))
                val old = intrinsic("interlockedCompareExchange", saved(), encode(valueArguments[1]!!), irGet(expected))
                +(if (reference) irEqeqeq(old, irGet(expected)) else irEquals(old, irGet(expected)))
            }
            "incrementAndGet" -> intrinsic("interlockedAdd", receiver, literal(1))
            "decrementAndGet" -> intrinsic("interlockedAdd", receiver, literal(-1))
            "addAndGet" -> intrinsic("interlockedAdd", receiver, argument())
            "getAndIncrement", "getAndDecrement", "getAndAdd" -> irBlock(resultType = storageType) {
                val saved = save(receiver)
                val delta = irTemporary(when (functionName) {
                    "getAndIncrement" -> literal(1)
                    "getAndDecrement" -> literal(-1)
                    else -> argument()
                })
                +subtract(intrinsic("interlockedAdd", saved(), irGet(delta)), irGet(delta))
            }
            "plusAssign", "minusAssign" -> irBlock(resultType = builtIns.unitType) {
                val delta = if (functionName == "plusAssign") argument() else subtract(literal(0), argument())
                +intrinsic("interlockedAdd", receiver, delta)
                +irUnit()
            }
            else -> error("Unexpected AtomicFU operation: $functionName")
        }
    }
}
