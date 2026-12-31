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
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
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

    override fun readReference(access: AtomicAccess) = intrinsic("volatileRead", access)

    private fun size(owner: IrExpression?) = irCall(field.type.classOrNull!!.getPropertyGetter("size")!!).apply {
        arguments[0] = irGetField(owner, field)
    }

    // Keep the original CLR bounds exception without a speculative non-atomic
    // load (or a projected-array read) on the successful path. The backing
    // array is final, so its address can be recomputed after argument evaluation.
    override fun checkElement(owner: IrValueDeclaration?, index: IrValueDeclaration): IrExpression {
        fun ownerValue() = owner?.let { irGet(it) }
        val negative = irCallOp(builtIns.lessFunByOperandType.getValue(builtIns.intClass),
            builtIns.booleanType, irGet(index), irInt(0))
        val pastEnd = irCallOp(builtIns.greaterOrEqualFunByOperandType.getValue(builtIns.intClass),
            builtIns.booleanType, irGet(index), size(ownerValue()))
        return irIfThen(builtIns.unitType, irIfThenElse(builtIns.booleanType, negative, irTrue(), pastEnd),
            irBlock(resultType = builtIns.unitType) {
                +location(AtomicAccess(ownerValue(), irGet(index)))
                +irUnit()
            })
    }

    override fun invokeFunctionOnAtomicHandler(
        receiver: AtomicAccess,
        operation: AtomicOperation,
        valueArguments: List<IrExpression?>
    ): IrExpression {
        if (valueArguments.isEmpty()) return emit(receiver, operation, emptyList())
        val result = when (operation) {
            AtomicOperation.WRITE, AtomicOperation.LAZY_SET, AtomicOperation.PLUS, AtomicOperation.MINUS -> builtIns.unitType
            AtomicOperation.CAS -> builtIns.booleanType
            else -> handler.valueType
        }
        // Evaluate Kotlin arguments in source order before materializing any
        // managed address. Only ordinary values may survive a suspension.
        return irBlock(resultType = result) {
            val owner = receiver.owner?.let { irTemporary(it) }
            val index = receiver.index?.let { irTemporary(it) }
            val values = valueArguments.map { irGet(irTemporary(it!!)) }
            +emit(AtomicAccess(owner?.let { irGet(it) }, index?.let { irGet(it) }), operation, values)
        }
    }

    private fun emit(receiver: AtomicAccess, operation: AtomicOperation, values: List<IrExpression>): IrExpression {
        fun argument() = values.first()
        val reference = handler.kind == AtomicKind.REF
        return when (operation) {
            AtomicOperation.SIZE -> size(receiver.owner)
            AtomicOperation.READ -> decode(intrinsic("volatileRead", receiver))
            // A release-only write is insufficient for a regular store followed by a load.
            AtomicOperation.WRITE -> irBlock(resultType = builtIns.unitType) {
                +intrinsic("interlockedExchange", receiver, encode(argument()))
                +irUnit()
            }
            AtomicOperation.LAZY_SET -> intrinsic("volatileWrite", receiver, encode(argument()))
            AtomicOperation.EXCHANGE -> decode(intrinsic("interlockedExchange", receiver, encode(argument())))
            AtomicOperation.CAS -> irBlock(resultType = builtIns.booleanType) {
                // CompareExchange takes update before expected. Evaluate each source argument once.
                val expected = irTemporary(encode(argument()))
                val old = intrinsic("interlockedCompareExchange", receiver, encode(values[1]), irGet(expected))
                +(if (reference) irEqeqeq(old, irGet(expected)) else irEquals(old, irGet(expected)))
            }
            AtomicOperation.INCREMENT -> intrinsic("interlockedAdd", receiver, literal(1))
            AtomicOperation.DECREMENT -> intrinsic("interlockedAdd", receiver, literal(-1))
            AtomicOperation.ADD -> intrinsic("interlockedAdd", receiver, argument())
            AtomicOperation.GET_INCREMENT, AtomicOperation.GET_DECREMENT, AtomicOperation.GET_ADD -> irBlock(resultType = storageType) {
                val delta = irTemporary(when (operation) {
                    AtomicOperation.GET_INCREMENT -> literal(1)
                    AtomicOperation.GET_DECREMENT -> literal(-1)
                    else -> argument()
                })
                +subtract(intrinsic("interlockedAdd", receiver, irGet(delta)), irGet(delta))
            }
            AtomicOperation.PLUS, AtomicOperation.MINUS -> irBlock(resultType = builtIns.unitType) {
                val delta = if (operation == AtomicOperation.PLUS) argument() else subtract(literal(0), argument())
                +intrinsic("interlockedAdd", receiver, delta)
                +irUnit()
            }
            else -> error("Unexpected AtomicFU operation: $operation")
        }
    }
}
