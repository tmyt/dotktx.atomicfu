/*
 * Copyright 2010-2024 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 *
 * Adapted from Kotlin 2.5.0's AtomicFU compiler plugin for DotKt.
 */
@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dotktx.atomicfu.compiler.common

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.builders.*
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.symbols.IrSymbol
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.typeOrFail
import org.jetbrains.kotlin.ir.util.getSimpleFunction

// The handler is known when the inline function is generated.
internal abstract class AbstractAtomicfuIrBuilder(
    protected val pluginContext: IrPluginContext,
    symbol: IrSymbol,
    protected val handler: AtomicHandler
) : IrBuilderWithScope(pluginContext, Scope(symbol), UNDEFINED_OFFSET, UNDEFINED_OFFSET) {
    private val irBuiltIns = pluginContext.irBuiltIns

    abstract fun invokeFunctionOnAtomicHandler(
        receiver: AtomicAccess,
        functionName: String,
        valueArguments: List<IrExpression?>
    ): IrExpression

    private fun invokeAction(action: IrValueParameter, value: IrExpression): IrCall {
        val invoke1Symbol = irBuiltIns.functionN(1).getSimpleFunction("invoke")!!
        return irCall(invoke1Symbol).apply {
            origin = IrStatementOrigin.INVOKE
            arguments[0] = irGet(action)
            arguments[1] = value
            type = (action.type as IrSimpleType).arguments.last().typeOrFail
        }
    }

    fun generateLoopBody(receiver: () -> AtomicAccess, action: IrValueParameter) =
        irBlockBody {
            +irWhile().apply {
                condition = irTrue()
                body = irBlock {
                    val cur = irTemporary(invokeFunctionOnAtomicHandler(receiver(), "get", emptyList()))
                    +invokeAction(action, irGet(cur))
                }
            }
        }

    fun generateUpdateBody(receiver: () -> AtomicAccess, action: IrValueParameter, functionName: String) =
        irBlockBody {
            +irWhile().apply {
                condition = irTrue()
                body = irBlock {
                    val cur = irTemporary(invokeFunctionOnAtomicHandler(receiver(), "get", emptyList()))
                    val upd = irTemporary(invokeAction(action, irGet(cur)))
                    +irIfThen(
                        type = irBuiltIns.unitType,
                        condition = invokeFunctionOnAtomicHandler(
                            receiver(), "compareAndSet", listOf(irGet(cur), irGet(upd))
                        ),
                        thenPart = when (functionName) {
                            "update" -> irReturnUnit()
                            "getAndUpdate" -> irReturn(irGet(cur))
                            "updateAndGet" -> irReturn(irGet(upd))
                            else -> error("Unsupported atomicfu inline loop function name: $functionName")
                        }
                    )
                }
            }
        }
}
