@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dotktx.atomicfu.compiler.common

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.properties
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

internal enum class AtomicOperation(val apiName: String) {
    READ("<get-value>"), WRITE("<set-value>"), LAZY_SET("lazySet"), EXCHANGE("getAndSet"), CAS("compareAndSet"),
    GET_INCREMENT("getAndIncrement"), GET_DECREMENT("getAndDecrement"),
    INCREMENT("incrementAndGet"), DECREMENT("decrementAndGet"),
    GET_ADD("getAndAdd"), ADD("addAndGet"), PLUS("plusAssign"), MINUS("minusAssign"),
    ELEMENT("get"), SIZE("<get-size>"),
    LOOP("loop"), UPDATE("update"), GET_UPDATE("getAndUpdate"), UPDATE_GET("updateAndGet");

    val isLoop get() = this == LOOP || this == UPDATE || this == GET_UPDATE || this == UPDATE_GET
}

// Resolve the API once. In particular a source extension can share both the
// package and the name of a standard loop. Only dependency symbols qualify.
internal class AtomicApi(context: IrPluginContext) {
    data class Wrapper(val kind: AtomicKind, val isArray: Boolean)

    private val wrappers = mutableMapOf<IrClassSymbol, Wrapper>()
    private val finder = context.finderForBuiltins()
    private val pkg = FqName("kotlinx.atomicfu")
    private val operations = mutableMapOf<IrSimpleFunctionSymbol, AtomicOperation>()
    private val factories = mutableSetOf<IrSimpleFunctionSymbol>()

    init {
        val members = AtomicOperation.entries.filterNot { it.isLoop }.associateBy { it.apiName }
        fun register(name: String, wrapper: Wrapper) {
            val type = finder.findClass(ClassId(pkg, Name.identifier(name))) ?: return
            if (type.owner.parent !is IrExternalPackageFragment) return
            wrappers[type] = wrapper
            for (member in type.owner.functions) {
                members[member.name.asString()]?.let { operations[member.symbol] = it }
            }
            for (property in type.owner.properties) {
                for (accessor in listOfNotNull(property.getter, property.setter)) {
                    members[accessor.name.asString()]?.let { operations[accessor.symbol] = it }
                }
            }
        }
        for (kind in AtomicKind.entries) {
            register(kind.scalarClass, Wrapper(kind, false))
            register(kind.arrayClass, Wrapper(kind, true))
        }
        fun external(name: String) = finder.findFunctions(CallableId(pkg, Name.identifier(name)))
            .filter { it.owner.parent is IrExternalPackageFragment }
        for (op in AtomicOperation.entries.filter { it.isLoop }) {
            val overloads = external(op.apiName).groupBy { symbol ->
                symbol.owner.parameters.singleOrNull { it.kind == IrParameterKind.ExtensionReceiver }?.type?.classOrNull
            }
            for (wrapper in wrappers.keys) {
                val symbol = overloads[wrapper]?.singleOrNull() ?: continue
                operations[symbol] = op
            }
        }
        factories.addAll(external("atomic"))
        factories.addAll(external("atomicArrayOfNulls"))
    }

    fun wrapper(symbol: IrClassSymbol?) = wrappers[symbol]
    operator fun get(symbol: IrSimpleFunctionSymbol) = operations[symbol]
    fun isFactory(symbol: IrSimpleFunctionSymbol) = symbol in factories
}
