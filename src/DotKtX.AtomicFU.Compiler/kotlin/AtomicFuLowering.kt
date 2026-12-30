@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dotktx.atomicfu.compiler

import dotktx.atomicfu.compiler.common.*
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.resolveFakeOverride
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.util.isPublishedApi
import org.jetbrains.kotlin.ir.visitors.*

internal object AtomicFuLowering : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val api = AtomicApi(pluginContext)
        val candidates = mutableMapOf<IrSimpleFunctionSymbol, AtomicHandler>()
        val traces = mutableSetOf<IrProperty>()
        val directDelegates = mutableListOf<AtomicHandler>()
        val inlineExtensions = mutableSetOf<IrSimpleFunction>()
        moduleFragment.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                if (declaration.isInline && !declaration.isSuspend && declaration.body != null &&
                    (declaration.visibility == DescriptorVisibilities.PRIVATE ||
                        declaration.visibility == DescriptorVisibilities.INTERNAL) &&
                    declaration.parameters.any { it.kind == IrParameterKind.ExtensionReceiver }) {
                    inlineExtensions.add(declaration)
                }
                declaration.acceptChildrenVoid(this)
            }

            override fun visitProperty(declaration: IrProperty) {
                declaration.acceptChildrenVoid(this)
                if (declaration.isPrivateTrace()) traces.add(declaration)
                candidate(declaration, pluginContext, api)?.let {
                    if (declaration.isDelegated) {
                        it.delegates.add(declaration)
                        directDelegates.add(it)
                    } else {
                        candidates[declaration.getter!!.symbol] = it
                        it.getters.add(declaration.getter!!.symbol)
                    }
                }
            }
        })
        if (candidates.isEmpty() && directDelegates.isEmpty() && traces.isEmpty()) return

        // A fake override has its own accessor symbol. Record aliases before
        // removing any declaration and reject all aliases as one unit.
        fun handler(symbol: IrSimpleFunctionSymbol?): AtomicHandler? {
            val getter = symbol?.owner ?: return null
            if (!getter.isFakeOverride) return candidates[symbol]
            if (getter.correspondingPropertySymbol == null) return null
            val original = getter.resolveFakeOverride()?.symbol ?: return null
            return candidates[original]?.also { it.getters.add(symbol) }
        }
        fun reject(symbol: IrSimpleFunctionSymbol?) {
            val candidate = handler(symbol) ?: return
            candidates.remove(candidate.property.getter!!.symbol)
        }

        // A single use of the wrapper as a value requires its original identity everywhere.
        val temporaries = mutableMapOf<IrValueSymbol, IrCall>()
        moduleFragment.acceptChildren(object : IrVisitor<Unit, IrElement>() {
            override fun visitElement(element: IrElement, data: IrElement) {
                when (element) {
                    // A delegate initialized from this object's own stable field can share its storage.
                    is IrProperty -> if (element.isDelegated) {
                        val get = element.backingField?.initializer?.expression as? IrCall
                        val source = handler(get?.symbol)
                        if (source != null && !source.isArray && source.property.parent == element.parent &&
                            (source.field.isStatic || (get!!.dispatchReceiver as? IrGetValue)?.symbol ==
                                (element.parent as? IrClass)?.thisReceiver?.symbol) &&
                            element.backingField!!.annotations.isEmpty()) {
                            source.delegates.add(element)
                            return
                        }
                    }
                    // The getter and its own field read disappear together.
                    is IrSimpleFunction -> if (handler(element.symbol) != null) return
                    is IrCall -> {
                        // An array element must also be consumed directly by a supported operation.
                        val array = element.dispatchReceiver as? IrCall
                        val arrayHandler = handler(array?.symbol)
                        if (arrayHandler?.isArray == true && api[element.symbol] == AtomicOperation.ELEMENT &&
                            !arrayHandler.supports(data, element, inlineExtensions, api)) {
                            reject(array!!.symbol)
                        }
                        val handler = handler(element.symbol)
                        if (handler != null && handler.isArray) {
                            val op = (data as? IrCall)?.let { api[it.symbol] }
                            if (data !is IrCall || data.dispatchReceiver !== element ||
                                (op != AtomicOperation.ELEMENT && op != AtomicOperation.SIZE)) {
                                reject(element.symbol)
                            } else {
                                handler.operations[data.symbol] = op
                            }
                        } else if (handler != null) {
                            // FIR saves the receiver before evaluating reordered named arguments.
                            if (!handler.field.isStatic && data is IrVariable && data.savedAtomicReceiver() === element) {
                                temporaries[data.symbol] = element
                            } else if (!handler.supports(data, element, inlineExtensions, api)) {
                                reject(element.symbol)
                            }
                        }
                    }
                    is IrGetValue -> {
                        val read = temporaries[element.symbol]
                        if (read != null && handler(read.symbol)?.supports(data, element, inlineExtensions, api) == false) {
                            reject(read.symbol)
                        }
                    }
                    is IrFieldAccessExpression -> {
                        val property = element.symbol.owner.correspondingPropertySymbol?.owner
                        val handler = handler(property?.getter?.symbol)
                        if (handler != null) {
                            if (element is IrSetField && handler.field.initializer == null &&
                                handler.acceptsFactory(element.value, api)) {
                                handler.initializations.add(element)
                            } else {
                                reject(property?.getter?.symbol)
                            }
                        }
                    }
                    is IrPropertyReference -> reject(element.symbol.owner.getter?.symbol)
                    is IrRichPropertyReference -> {
                        val property = element.reflectionTargetSymbol?.owner as? IrProperty
                        reject(property?.getter?.symbol)
                    }
                    is IrFunctionReference -> reject(element.symbol as? IrSimpleFunctionSymbol)
                }
                element.acceptChildren(this, if (element is IrExpression && element.atomicReceiver() !== element) data else element)
            }
        }, moduleFragment)
        val handlers = candidates.values.filter {
            it.field.initializer != null || it.initializations.isNotEmpty()
        } + directDelegates
        AtomicfuDotKtIrTransformer(pluginContext).transform(moduleFragment, handlers)
        removeUnusedTraces(moduleFragment, traces)
    }

    private fun candidate(property: IrProperty, context: IrPluginContext, api: AtomicApi): AtomicHandler? {
        val owner = property.parent
        if (owner !is IrFile && (owner !is IrClass || owner.isValue ||
                (owner.kind != ClassKind.CLASS && owner.kind != ClassKind.OBJECT))) return null
        val getter = property.getter ?: return null
        val field = property.backingField ?: return null
        if (property.annotations.isNotEmpty() || getter.annotations.isNotEmpty() || field.annotations.isNotEmpty()) return null
        if (property.isDelegated) {
            if (getter.origin != IrDeclarationOrigin.DELEGATED_PROPERTY_ACCESSOR) return null
        } else {
            val moduleLocal = property.isModuleLocal() || (owner is IrClass && owner.isModuleLocal())
            if (!moduleLocal || property.isVar || property.modality != Modality.FINAL ||
                property.overriddenSymbols.isNotEmpty() || getter.origin != IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR) return null
        }
        val type = field.type as? IrSimpleType ?: return null
        val (kind, array) = api.wrapper(type.classOrNull) ?: return null
        val builtIns = context.irBuiltIns
        val valueType = when (kind) {
            AtomicKind.INT -> builtIns.intType
            AtomicKind.LONG -> builtIns.longType
            AtomicKind.BOOLEAN -> builtIns.booleanType
            AtomicKind.REF -> type.arguments.single().typeOrNull ?: return null
        }
        // A concrete value type would be re-boxed between a read and an identity CAS.
        if (kind == AtomicKind.REF && (valueType.makeNotNull().isPrimitiveType() || valueType.classOrNull?.owner?.isValue == true)) return null
        val elementType = if (array && kind == AtomicKind.REF) valueType.makeNullable() else valueType
        val handler = AtomicHandler(property, kind, elementType, array)
        val initializer = field.initializer?.expression
        return when {
            initializer != null -> handler.takeIf { it.acceptsFactory(initializer, api) }
            property.isDelegated -> null
            else -> handler
        }
    }

    private fun IrDeclarationWithVisibility.isModuleLocal() =
        visibility == DescriptorVisibilities.PRIVATE ||
            (visibility == DescriptorVisibilities.INTERNAL && !isPublishedApi())

    private fun AtomicHandler.acceptsFactory(factory: IrExpression, api: AtomicApi): Boolean {
        if (factory !is IrFunctionAccessExpression || field.type != factory.type ||
            factory.arguments.firstOrNull() == null) return false
        if (factory.arguments.size != 1 && (isArray || factory.arguments.size != 2 ||
                factory.arguments[1]?.isTraceArgument() != true)) return false
        if (isArray && factory is IrConstructorCall) return factory.symbol.owner.parent == field.type.classOrNull?.owner
        return factory is IrCall && api.isFactory(factory.symbol)
    }

    // A user extension can itself call another extension. Check the whole chain before
    // changing storage, including uses of the receiver captured by nested lambdas.
    private fun AtomicHandler.supports(
        parent: IrElement,
        read: IrExpression,
        inlineExtensions: Set<IrSimpleFunction>,
        api: AtomicApi
    ): Boolean {
        if (parent !is IrCall) return false
        val method = parent.symbol.owner
        val op = api[parent.symbol]
        if (parent.dispatchReceiver?.atomicReceiver() === read) {
            if (op == null || method.parent != read.type.classOrNull?.owner) return false
            operations[parent.symbol] = op
            return true
        }
        val receiver = method.parameters.find { it.kind == IrParameterKind.ExtensionReceiver } ?: return false
        if (parent.arguments[receiver.indexInParameters]?.atomicReceiver() !== read ||
            receiver.type.classOrNull != read.type.classOrNull) return false
        if (op?.isLoop == true) {
            operations[parent.symbol] = op
            return true
        }
        if (method !in inlineExtensions || receiver.type.isNullable() ||
            (method.parent !is IrFile && method.parent != property.parent)) return false
        if (!extensions.add(method)) return true
        var safe = true
        method.acceptChildren(object : IrVisitor<Unit, IrElement>() {
            override fun visitElement(element: IrElement, data: IrElement) {
                if (!safe) return
                if (element is IrGetValue && element.symbol == receiver.symbol) {
                    safe = supports(data, element, inlineExtensions, api)
                } else {
                    element.acceptChildren(this, if (element is IrExpression && element.atomicReceiver() !== element) data else element)
                }
            }
        }, method)
        return safe
    }
}
