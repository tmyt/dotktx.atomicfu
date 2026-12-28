@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dotktx.atomicfu.compiler

import dotktx.atomicfu.compiler.common.*
import dotktx.atomicfu.compiler.common.AbstractAtomicfuTransformer.Companion.ATOMICFU_LOOP_FUNCTIONS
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
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.util.isPublishedApi
import org.jetbrains.kotlin.ir.visitors.*
import org.jetbrains.kotlin.name.FqName

private val operations = setOf(
    "<get-value>", "<set-value>", "lazySet", "getAndSet", "compareAndSet",
    "getAndIncrement", "getAndDecrement", "incrementAndGet", "decrementAndGet",
    "getAndAdd", "addAndGet", "plusAssign", "minusAssign"
)

internal object AtomicFuLowering : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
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
                candidate(declaration, pluginContext)?.let {
                    if (declaration.isDelegated) {
                        it.delegates.add(declaration)
                        directDelegates.add(it)
                    } else {
                        candidates[declaration.getter!!.symbol] = it
                    }
                }
            }
        })
        if (candidates.isEmpty() && directDelegates.isEmpty() && traces.isEmpty()) return

        // A single use of the wrapper as a value requires its original identity everywhere.
        val temporaries = mutableMapOf<IrValueSymbol, IrCall>()
        moduleFragment.acceptChildren(object : IrVisitor<Unit, IrElement>() {
            override fun visitElement(element: IrElement, data: IrElement) {
                when (element) {
                    // A delegate initialized from this object's own stable field can share its storage.
                    is IrProperty -> if (element.isDelegated) {
                        val get = element.backingField?.initializer?.expression as? IrCall
                        val source = candidates[get?.symbol]
                        if (source != null && !source.isArray && source.property.parent == element.parent &&
                            (source.field.isStatic || (get!!.dispatchReceiver as? IrGetValue)?.symbol ==
                                (element.parent as? IrClass)?.thisReceiver?.symbol) &&
                            element.backingField!!.annotations.isEmpty()) {
                            source.delegates.add(element)
                            return
                        }
                    }
                    // The getter and its own field read disappear together.
                    is IrSimpleFunction -> if (element.symbol in candidates) return
                    is IrCall -> {
                        // An array element must also be consumed directly by a supported operation.
                        val array = element.dispatchReceiver as? IrCall
                        val arrayHandler = candidates[array?.symbol]
                        if (arrayHandler?.isArray == true && element.symbol.owner.name.asString() == "get" &&
                            !arrayHandler.supports(data, element, inlineExtensions)) {
                            candidates.remove(array!!.symbol)
                        }
                        val handler = candidates[element.symbol]
                        if (handler != null && handler.isArray) {
                            if (data !is IrCall || data.dispatchReceiver !== element ||
                                data.symbol.owner.name.asString() !in setOf("get", "<get-size>")) {
                                candidates.remove(element.symbol)
                            }
                        } else if (handler != null) {
                            // FIR saves the receiver before evaluating reordered named arguments.
                            if (!handler.field.isStatic && data is IrVariable && !data.isVar &&
                                data.origin == IrDeclarationOrigin.IR_TEMPORARY_VARIABLE) {
                                temporaries[data.symbol] = element
                            } else if (!handler.supports(data, element, inlineExtensions)) {
                                candidates.remove(element.symbol)
                            }
                        }
                    }
                    is IrGetValue -> {
                        val read = temporaries[element.symbol]
                        if (read != null && candidates[read.symbol]?.supports(data, element, inlineExtensions) == false) {
                            candidates.remove(read.symbol)
                        }
                    }
                    is IrFieldAccessExpression -> {
                        val property = element.symbol.owner.correspondingPropertySymbol?.owner
                        val handler = candidates[property?.getter?.symbol]
                        if (handler != null) {
                            if (element is IrSetField && handler.field.initializer == null &&
                                handler.acceptsFactory(element.value)) {
                                handler.initializations.add(element)
                            } else {
                                candidates.remove(property!!.getter!!.symbol)
                            }
                        }
                    }
                    is IrPropertyReference -> candidates.remove(element.symbol.owner.getter?.symbol)
                    is IrRichPropertyReference -> {
                        val property = element.reflectionTargetSymbol?.owner as? IrProperty
                        candidates.remove(property?.getter?.symbol)
                    }
                    is IrFunctionReference -> candidates.remove(element.symbol)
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

    private fun candidate(property: IrProperty, context: IrPluginContext): AtomicHandler? {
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
        val fqName = type.classFqName ?: return null
        if (fqName.parent().asString() != "kotlinx.atomicfu") return null
        val name = fqName.shortName().asString()
        val array = name.endsWith("Array")
        val builtIns = context.irBuiltIns
        val (kind, valueType) = when (name) {
            "AtomicInt", "AtomicIntArray" -> AtomicKind.INT to builtIns.intType
            "AtomicLong", "AtomicLongArray" -> AtomicKind.LONG to builtIns.longType
            "AtomicBoolean", "AtomicBooleanArray" -> AtomicKind.BOOLEAN to builtIns.booleanType
            "AtomicRef", "AtomicArray" -> AtomicKind.REF to (type.arguments.single().typeOrNull ?: return null)
            else -> return null
        }
        // A concrete value type would be re-boxed between a read and an identity CAS.
        if (kind == AtomicKind.REF && (valueType.makeNotNull().isPrimitiveType() || valueType.classOrNull?.owner?.isValue == true)) return null
        val elementType = if (array && kind == AtomicKind.REF) valueType.makeNullable() else valueType
        val handler = AtomicHandler(property, kind, elementType, array)
        val initializer = field.initializer?.expression
        return when {
            initializer != null -> handler.takeIf { it.acceptsFactory(initializer) }
            property.isDelegated -> null
            else -> handler
        }
    }

    private fun IrDeclarationWithVisibility.isModuleLocal() =
        visibility == DescriptorVisibilities.PRIVATE ||
            (visibility == DescriptorVisibilities.INTERNAL && !isPublishedApi())

    private fun AtomicHandler.acceptsFactory(factory: IrExpression): Boolean {
        if (factory !is IrFunctionAccessExpression || field.type != factory.type ||
            factory.arguments.firstOrNull() == null) return false
        if (factory.arguments.size != 1 && (isArray || factory.arguments.size != 2 ||
                factory.arguments[1]?.isTraceArgument() != true)) return false
        if (isArray && factory is IrConstructorCall) return factory.symbol.owner.parent == field.type.classOrNull?.owner
        val expected = if (isArray) "atomicArrayOfNulls" else "atomic"
        return factory is IrCall && factory.symbol.owner.fqNameWhenAvailable == FqName("kotlinx.atomicfu.$expected")
    }

    // A user extension can itself call another extension. Check the whole chain before
    // changing storage, including uses of the receiver captured by nested lambdas.
    private fun AtomicHandler.supports(
        parent: IrElement,
        read: IrExpression,
        inlineExtensions: Set<IrSimpleFunction>
    ): Boolean {
        if (parent !is IrCall) return false
        val method = parent.symbol.owner
        val name = method.name.asString()
        if (parent.dispatchReceiver?.atomicReceiver() === read) {
            return method.parent == read.type.classOrNull?.owner && name in operations
        }
        val receiver = method.parameters.find { it.kind == IrParameterKind.ExtensionReceiver } ?: return false
        if (parent.arguments[receiver.indexInParameters]?.atomicReceiver() !== read ||
            receiver.type.classOrNull != read.type.classOrNull) return false
        if (name in ATOMICFU_LOOP_FUNCTIONS && method.isInline && method.parameters.size == 2 &&
            method.fqNameWhenAvailable == FqName("kotlinx.atomicfu.$name")) return true
        if (method !in inlineExtensions || receiver.type.isNullable() ||
            (method.parent !is IrFile && method.parent != property.parent)) return false
        if (!extensions.add(method)) return true
        var safe = true
        method.acceptChildren(object : IrVisitor<Unit, IrElement>() {
            override fun visitElement(element: IrElement, data: IrElement) {
                if (!safe) return
                if (element is IrGetValue && element.symbol == receiver.symbol) {
                    safe = supports(data, element, inlineExtensions)
                } else {
                    element.acceptChildren(this, if (element is IrExpression && element.atomicReceiver() !== element) data else element)
                }
            }
        }, method)
        return safe
    }
}
