@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dotktx.atomicfu.compiler.common

import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrSetField
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName

internal enum class AtomicKind { INT, LONG, BOOLEAN, REF }

// A CLR handler is specific to the field whose address the backend will take.
internal class AtomicHandler(
    val property: IrProperty,
    val kind: AtomicKind,
    val valueType: IrType,
    val isArray: Boolean
) {
    val field = property.backingField!!
    val initializations = mutableListOf<IrSetField>()
    val delegates = mutableListOf<IrProperty>()
    val extensions = mutableSetOf<IrSimpleFunction>()
    val container get() = field.parent as IrDeclarationContainer
    val ownerType get() = if (field.isStatic) null else (container as IrClass).thisReceiver!!.type
}

// The receiver of an operation consists of the owner (absent for static storage)
// and, for arrays, the index. Both are evaluated once before invoking an inline helper.
internal class AtomicAccess(val owner: IrExpression?, val index: IrExpression? = null)


// Match the upstream unchecked AtomicRef<A> as AtomicRef<B> pattern. Only the
// read result changes type. A safe cast or a cast to another wrapper may escape.
internal fun IrExpression.atomicReceiver(): IrExpression =
    if (this is IrTypeOperatorCall && (operator == IrTypeOperator.CAST || operator == IrTypeOperator.IMPLICIT_CAST) &&
        type.classFqName?.asString() == "kotlinx.atomicfu.AtomicRef" && type.classFqName == argument.type.classFqName)
        argument.atomicReceiver()
    else this
