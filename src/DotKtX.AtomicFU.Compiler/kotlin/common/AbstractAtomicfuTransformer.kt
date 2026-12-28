/*
 * Copyright 2010-2024 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 *
 * Adapted from Kotlin 2.5.0's AtomicFU compiler plugin for DotKt.
 */
@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dotktx.atomicfu.compiler.common

import org.jetbrains.kotlin.backend.common.IrElementTransformerVoidWithContext
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.builders.declarations.buildReceiverParameter
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irTemporary
import org.jetbrains.kotlin.ir.builders.irImplicitCast
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.*
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.file
import org.jetbrains.kotlin.ir.visitors.transformChildrenVoid
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.utils.addToStdlib.assignFrom

private val ATOMICFU_GENERATED_FUNCTION by IrDeclarationOriginImpl.Synthetic

// DotKt recognizes a receiverless class method as static only for source declarations.
private val AtomicHandler.helperOrigin: IrDeclarationOrigin
    get() = if (field.isStatic) IrDeclarationOrigin.DEFINED else ATOMICFU_GENERATED_FUNCTION

// Adapted from backend/common/AbstractAtomicfuTransformer. Transform only
// properties approved by the backend, preserving other AtomicFU runtime uses.
internal abstract class AbstractAtomicfuTransformer(protected val pluginContext: IrPluginContext) {
    private val atomicfuPropertyToAtomicHandler = mutableMapOf<IrSimpleFunctionSymbol, AtomicHandler>()
    private val receivers = mutableMapOf<IrValueSymbol, AtomicHandler>()
    private val indices = mutableMapOf<IrValueSymbol, IrValueParameter>()
    private val extensions = mutableMapOf<Pair<AtomicHandler, IrSimpleFunction>, IrSimpleFunction>()
    private val checks = mutableMapOf<AtomicHandler, IrSimpleFunction>()
    private val helpers = mutableMapOf<Pair<AtomicHandler, AtomicOperation>, IrSimpleFunction>()

    protected abstract fun createAtomicHandler(handler: AtomicHandler)
    protected abstract fun createBuilder(symbol: IrSymbol, handler: AtomicHandler): AbstractAtomicfuIrBuilder

    fun transform(moduleFragment: IrModuleFragment, handlers: Collection<AtomicHandler>) {
        for (handler in handlers) {
            for (getter in handler.getters) atomicfuPropertyToAtomicHandler[getter] = handler
            createAtomicHandler(handler)
            for (delegate in handler.delegates) transformDelegatedAtomic(handler, delegate)
        }
        // Clone before transforming calls, including any calls on other fields in the body.
        for (handler in handlers) {
            for (extension in handler.extensions) {
                extensions[handler to extension] = generateExtensionForAtomicHandler(handler, extension)
            }
        }
        moduleFragment.transformChildrenVoid(AtomicFunctionCallTransformer())
        for ((handler, check) in checks) handler.container.declarations.add(check)
        for ((key, helper) in helpers) key.first.container.declarations.add(helper)
    }

    // Keep the source property's accessors. Both "by atomic(...)" and "by backing"
    // use the same operations as explicit .value accesses on the underlying handler.
    private fun transformDelegatedAtomic(handler: AtomicHandler, property: IrProperty) {
        if (property == handler.property && !handler.field.isStatic) {
            val declarations = handler.container.declarations
            declarations.add(declarations.indexOf(property), handler.field)
        }
        if (property != handler.property || !handler.field.isStatic) property.backingField = null
        property.isDelegated = false
        for (accessor in listOfNotNull(property.getter, property.setter)) {
            val builder = createBuilder(accessor.symbol, handler)
            accessor.body = builder.irBlockBody {
                val owner = if (handler.field.isStatic) null else irGet(accessor.dispatchReceiverParameter!!)
                val access = AtomicAccess(owner)
                if (accessor == property.getter) {
                    +irReturn(builder.invokeFunctionOnAtomicHandler(access, AtomicOperation.READ, emptyList()))
                } else {
                    +builder.invokeFunctionOnAtomicHandler(access, AtomicOperation.WRITE, listOf(irGet(accessor.parameters.last())))
                }
            }
        }
    }

    // As in the upstream AtomicExtensionTransformer, replace the extension receiver with
    // the handler. Copying the entire function remaps returns, type and value parameters
    // together and leaves the original available to callers that still use wrappers.
    private fun generateExtensionForAtomicHandler(handler: AtomicHandler, original: IrSimpleFunction): IrSimpleFunction {
        val owner = handler.container
        return original.deepCopyWithSymbols(owner).apply {
            name = Name.identifier("atomicfu\$ext\$${extensions.size}\$${handler.field.name}")
            visibility = DescriptorVisibilities.PRIVATE
            origin = handler.helperOrigin
            correspondingPropertySymbol = null
            val parameter = parameters.single { it.kind == IrParameterKind.ExtensionReceiver }
            receivers[parameter.symbol] = handler
            val position = parameter.indexInParameters
            val ownerParameter = handler.ownerType?.let {
                parameter.type = it
                parameter.kind = if (dispatchReceiverParameter == null) IrParameterKind.DispatchReceiver else IrParameterKind.Regular
                parameter
            }
            val originalParameters = parameters.toList()
            val index = if (handler.isArray) {
                addValueParameter("index\$atomicfu", pluginContext.irBuiltIns.intType).also { indices[parameter.symbol] = it }
            } else null
            parameters = specialize(originalParameters, position, ownerParameter, index, original.dispatchReceiverParameter == null)
            owner.declarations.add(this)
        }
    }

    // A new dispatch receiver precedes context parameters. For member
    // extensions the original dispatch receiver stays in place and the field
    // owner becomes a regular argument following all context parameters.
    private fun <T> specialize(
        original: List<T>, receiver: Int, owner: T?, index: T?, newDispatch: Boolean
    ): List<T> = buildList {
        if (newDispatch && owner != null) add(owner)
        addAll(original.take(receiver))
        if (!newDispatch && owner != null) add(owner)
        if (index != null) add(index)
        addAll(original.drop(receiver + 1))
    }

    private inner class AtomicFunctionCallTransformer : IrElementTransformerVoidWithContext() {
        override fun visitBlockBody(body: IrBlockBody): IrBody {
            body.statements.removeAll { it.isTraceCall() }
            return super.visitBlockBody(body)
        }

        override fun visitContainerExpression(expression: IrContainerExpression): IrExpression {
            expression.statements.removeAll { it.isTraceCall() }
            return super.visitContainerExpression(expression)
        }

        override fun visitClassNew(declaration: IrClass): IrStatement {
            declaration.declarations.removeAll {
                it is IrProperty && it.isFakeOverride && it.getter?.symbol in atomicfuPropertyToAtomicHandler
            }
            return super.visitClassNew(declaration)
        }

        override fun visitPropertyNew(declaration: IrProperty): IrStatement {
            val handler = atomicfuPropertyToAtomicHandler[declaration.getter?.symbol]
                ?: return super.visitPropertyNew(declaration)
            // DotKt emits static storage from the containing property.
            return if (handler.field.isStatic) super.visitPropertyNew(declaration) else visitField(handler.field)
        }

        // FIR may save the receiver first when a call reorders named arguments.
        override fun visitVariable(declaration: IrVariable): IrStatement {
            val read = declaration.savedAtomicReceiver()
            val handler = atomicfuPropertyToAtomicHandler[read?.symbol]
            if (handler != null) {
                declaration.initializer = read!!.dispatchReceiver
                declaration.type = read.dispatchReceiver!!.type
                receivers[declaration.symbol] = handler
            }
            return super.visitVariable(declaration)
        }

        override fun visitCall(expression: IrCall): IrExpression {
            expression.transformChildrenVoid(this)
            val operation = expression.symbol.owner
            val receiverIndex = operation.parameters.indexOfFirst { it.kind == IrParameterKind.ExtensionReceiver }
                .takeIf { it >= 0 } ?: 0
            val receiver = expression.arguments.getOrNull(receiverIndex)?.atomicReceiver()
            val array = (receiver as? IrCall)?.dispatchReceiver as? IrCall
            val element = atomicfuPropertyToAtomicHandler[array?.symbol]?.takeIf {
                it.isArray && receiver is IrCall && it.operations[receiver.symbol] == AtomicOperation.ELEMENT
            }
            val handler = element ?: when (receiver) {
                is IrCall -> atomicfuPropertyToAtomicHandler[receiver.symbol]
                is IrGetValue -> receivers[receiver.symbol]
                else -> null
            } ?: return expression
            val op = handler.operations[expression.symbol]
            // Leave array.get(index) intact until the outer operation is visited.
            if (op == AtomicOperation.ELEMENT) return expression
            val builder = createBuilder(currentScope!!.scope.scopeOwnerSymbol, handler).apply {
                startOffset = expression.startOffset
                endOffset = expression.endOffset
            }
            val access = when {
                element != null -> AtomicAccess(array!!.dispatchReceiver, receiver.arguments[1])
                receiver is IrGetValue -> AtomicAccess(
                    if (handler.field.isStatic) null else builder.irGet(receiver.symbol.owner),
                    indices[receiver.symbol]?.let { builder.irGet(it) }
                )
                else -> AtomicAccess((receiver as IrCall).dispatchReceiver)
            }
            val needsAccessor = currentFile != handler.field.file || handler.getters.size > 1
            val extension = extensions[handler to operation]
            val target = extension ?: when {
                op == null -> return expression
                op.isLoop -> getOrBuildAtomicfuLoop(handler, op)
                needsAccessor -> getOrBuildAccessor(handler, operation, op)
                else -> null
            }
            fun invoke(location: AtomicAccess): IrExpression {
                if (target != null) {
                    if (needsAccessor) target.visibility = DescriptorVisibilities.INTERNAL
                    return builder.irCall(target).apply {
                        type = expression.type
                        arguments.assignFrom(specialize(expression.arguments, receiverIndex, location.owner, location.index,
                            operation.dispatchReceiverParameter == null))
                        if (extension != null) typeArguments.assignFrom(expression.typeArguments)
                    }
                }
                val result = builder.invokeFunctionOnAtomicHandler(location, op!!, expression.arguments.drop(1))
                return if (handler.kind == AtomicKind.REF && (op == AtomicOperation.READ || op == AtomicOperation.EXCHANGE) &&
                    result.type != expression.type) builder.irImplicitCast(result, expression.type) else result
            }
            // Array.get is part of evaluating the receiver, even if an inline
            // extension never uses it. Check the element before any arguments.
            if (element == null || (target == null && expression.arguments.size == 1)) return invoke(access)
            return builder.irBlock(resultType = expression.type) {
                val owner = access.owner?.let { irTemporary(it) }
                val index = irTemporary(access.index!!)
                if (needsAccessor) {
                    +irCall(getOrBuildElementCheck(handler)).apply {
                        arguments.assignFrom(listOfNotNull(owner?.let { irGet(it) }, irGet(index)))
                    }
                } else {
                    +builder.checkElement(owner, index)
                }
                +invoke(AtomicAccess(owner?.let { irGet(it) }, irGet(index)))
            }
        }
    }

    private fun getOrBuildElementCheck(handler: AtomicHandler) = checks.getOrPut(handler) {
        pluginContext.irFactory.buildFun {
            name = Name.identifier("atomicfu\$check\$${handler.field.name}")
            visibility = DescriptorVisibilities.INTERNAL
            origin = handler.helperOrigin
            returnType = pluginContext.irBuiltIns.unitType
        }.apply {
            val receiver = addOwner(handler)
            val index = addValueParameter("index", pluginContext.irBuiltIns.intType)
            val builder = createBuilder(symbol, handler)
            body = builder.irBlockBody {
                +builder.checkElement(receiver, index)
            }
        }
    }

    private fun IrSimpleFunction.addOwner(handler: AtomicHandler): IrValueParameter? {
        parent = handler.container
        val owner = handler.ownerType ?: return null
        return buildReceiverParameter {
            kind = IrParameterKind.DispatchReceiver
            type = owner
        }.also { parameters = listOf(it) }
    }

    // IR forbids direct references to a backing field in another file. Keep
    // the by-ref intrinsic in the declaring type, never pass storage by value.
    private fun getOrBuildAccessor(handler: AtomicHandler, operation: IrSimpleFunction, op: AtomicOperation): IrSimpleFunction =
        helpers.getOrPut(handler to op) {
            val suffix = when (op) {
                AtomicOperation.READ -> "read"
                AtomicOperation.WRITE -> "write"
                AtomicOperation.SIZE -> "size"
                else -> op.apiName
            }
            pluginContext.irFactory.buildFun {
                name = Name.identifier("atomicfu\$$suffix\$${handler.field.name}")
                visibility = DescriptorVisibilities.INTERNAL
                origin = handler.helperOrigin
                returnType = if (op == AtomicOperation.READ || op == AtomicOperation.EXCHANGE) handler.valueType else operation.returnType
            }.apply {
                val receiver = addOwner(handler)
                val index = if (handler.isArray && op != AtomicOperation.SIZE) {
                    addValueParameter("index\$atomicfu", pluginContext.irBuiltIns.intType)
                } else null
                val values = operation.parameters.drop(1).mapIndexed { i, _ ->
                    addValueParameter("value$i", handler.valueType)
                }
                val builder = createBuilder(symbol, handler)
                body = builder.irBlockBody {
                    val access = AtomicAccess(receiver?.let { irGet(it) }, index?.let { irGet(it) })
                    +irReturn(builder.invokeFunctionOnAtomicHandler(access, op, values.map { irGet(it) }))
                }
            }
        }

    // JVM/Native pass an updater or property getter. Specialize each inline
    // helper to the actual field, keeping the original receiver and action.
    private fun getOrBuildAtomicfuLoop(handler: AtomicHandler, op: AtomicOperation): IrSimpleFunction =
        helpers.getOrPut(handler to op) {
            val functionName = op.apiName
            val builtIns = pluginContext.irBuiltIns
            val valueType = handler.valueType
            pluginContext.irFactory.buildFun {
                name = Name.identifier("atomicfu\$$functionName\$${handler.field.name}")
                isInline = true
                visibility = DescriptorVisibilities.PRIVATE
                origin = handler.helperOrigin
                returnType = when (op) {
                    AtomicOperation.LOOP -> builtIns.nothingType
                    AtomicOperation.UPDATE -> builtIns.unitType
                    else -> valueType
                }
            }.apply {
                val receiver = addOwner(handler)
                val index = if (handler.isArray) addValueParameter("index\$atomicfu", builtIns.intType) else null
                val resultType = if (op == AtomicOperation.LOOP) builtIns.unitType else valueType
                val action = addValueParameter("action", builtIns.functionN(1).symbol.typeWith(valueType, resultType))
                val builder = createBuilder(symbol, handler)
                fun access() = AtomicAccess(receiver?.let { builder.irGet(it) }, index?.let { builder.irGet(it) })
                body = if (op == AtomicOperation.LOOP) {
                    builder.generateLoopBody(::access, action)
                } else {
                    builder.generateUpdateBody(::access, action, op)
                }
            }
        }
}
