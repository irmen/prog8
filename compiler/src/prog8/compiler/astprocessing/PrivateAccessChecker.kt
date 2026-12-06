package prog8.compiler.astprocessing

import prog8.ast.*
import prog8.ast.expressions.ArrayIndexedExpression
import prog8.ast.expressions.ArrayIndexedPtrDereference
import prog8.ast.expressions.BinaryExpression
import prog8.ast.expressions.IdentifierReference
import prog8.ast.expressions.PtrDereference
import prog8.ast.statements.*
import prog8.ast.walk.IAstVisitor
import prog8.code.core.IErrorReporter
import prog8.code.core.Position

internal class PrivateAccessChecker(
    private val program: Program,
    private val errors: IErrorReporter
) : IAstVisitor {

    override fun visit(identifier: IdentifierReference) {
        val parentExpr = identifier.parent as? BinaryExpression
        if (parentExpr?.operator == ".") {
            return  // dotted access is checked as a whole path at the BinaryExpression itself
        }

        val privateError = if (identifier.nameInSource.size == 1) {
            checkUnqualifiedAccess(identifier)
        } else {
            checkQualifiedAccess(identifier)
        }
        if (privateError != null) {
            errors.err("cannot access $privateError from outside its block", identifier.position)
        }

        super.visit(identifier)
    }

    override fun visit(expr: BinaryExpression) {
        // dotted access with an array index (block.array[0]) does not parse into a single
        // scoped identifier but as a '.' BinaryExpression; check the combined path at the
        // outermost dot expression, inner ones are covered by the combined path
        val parentIsDot = (expr.parent as? BinaryExpression)?.operator == "."
        if (expr.operator == "." && !parentIsDot) {
            val (parts, position) = combineDottedPath(expr)
            if (parts != null && parts.size > 1) {
                checkAccessPath(expr, parts, position)
            }
        }

        super.visit(expr)
    }

    override fun visit(deref: PtrDereference) {
        // pointer dereference chains are not traversed by the default visitor
        checkAccessPath(deref, deref.chain.filter { it.isNotEmpty() }, deref.position)
        super.visit(deref)
    }

    override fun visit(deref: ArrayIndexedPtrDereference) {
        val names = deref.chain.map { it.first }.filter { it.isNotEmpty() }
        checkAccessPath(deref, names, deref.position)
        super.visit(deref)
    }

    private fun combineDottedPath(expr: BinaryExpression): Pair<List<String>?, Position> {
        val parts = mutableListOf<String>()
        var position = expr.position
        var node: Node = expr
        while (node is BinaryExpression && node.operator == ".") {
            when (val right = node.right) {
                is IdentifierReference -> {
                    if (parts.isEmpty())
                        position = right.position
                    parts.addAll(0, right.nameInSource)
                }
                is ArrayIndexedExpression -> {
                    val arrayvar = right.plainarrayvar ?: return null to position
                    if (parts.isEmpty())
                        position = arrayvar.position
                    parts.addAll(0, arrayvar.nameInSource)
                }
                is PtrDereference -> {
                    val names = right.chain.filter { it.isNotEmpty() }
                    if (names.isEmpty())
                        return null to position
                    if (parts.isEmpty())
                        position = right.position
                    parts.addAll(0, names)
                }
                is ArrayIndexedPtrDereference -> {
                    val names = right.chain.map { it.first }.filter { it.isNotEmpty() }
                    if (names.isEmpty())
                        return null to position
                    if (parts.isEmpty())
                        position = right.position
                    parts.addAll(0, names)
                }
                else -> return null to position
            }
            node = node.left
        }
        return when (node) {
            is IdentifierReference -> {
                parts.addAll(0, node.nameInSource)
                parts to position
            }
            else -> null to position
        }
    }

    private fun checkAccessPath(anchor: Node, names: List<String>, position: Position) {
        if (names.isEmpty())
            return
        val identifier = IdentifierReference(names, position)
        identifier.linkParents(anchor)
        val privateError = if (names.size == 1) {
            checkUnqualifiedAccess(identifier)
        } else {
            checkQualifiedAccess(identifier)
        }
        if (privateError != null) {
            errors.err("cannot access $privateError from outside its block", identifier.position)
        }
    }

    private fun checkUnqualifiedAccess(identifier: IdentifierReference): String? {
        val stmt = identifier.targetStatement(program.builtinFunctions)
        return checkAccess(identifier, stmt, identifier.nameInSource)
    }

    private fun checkQualifiedAccess(identifier: IdentifierReference): String? {
        // dotted names can resolve to struct field references (of struct instances and pointers);
        // resolve progressively shorter prefixes so that private variables anywhere in the path are found
        val parts = identifier.nameInSource
        val scope = identifier.definingScope
        for (prefixLen in parts.size downTo 2) {
            val stmt = scope.lookup(parts.take(prefixLen))
            val privateError = when (stmt) {
                is VarDecl -> checkAccess(identifier, stmt, parts)
                is Subroutine -> checkAccess(identifier, stmt, parts)
                is StructDecl -> checkAccess(identifier, stmt, parts)
                is Enumeration -> checkAccess(identifier, stmt, parts)
                is StructFieldRef -> {
                    val instance = scope.lookup(stmt.pointer.nameInSource.dropLast(1)) as? VarDecl
                    if (instance != null)
                        checkAccess(identifier, instance, parts)
                    else
                        null
                }
                else -> null
            }
            if (privateError != null)
                return privateError
        }
        return null
    }

    private fun checkAccess(identifier: IdentifierReference, stmt: Statement?, nameInSource: List<String>): String? {
        val (visibility, definingBlock) = when (stmt) {
            is VarDecl -> stmt.visibility to stmt.definingBlock
            is Subroutine -> stmt.visibility to stmt.definingBlock
            is StructDecl -> stmt.visibility to stmt.definingBlock
            is Enumeration -> stmt.visibility to stmt.definingBlock
            else -> return null
        }
        val definingBlockHasOption = "private_symbols" in definingBlock.options()
        val moduleHasOption = if (!definingBlockHasOption) {
            val module = findParentNode<Module>(definingBlock)
            module != null && "private_symbols" in module.options()
        } else false

        val isPrivateSymbolsMode = definingBlockHasOption || moduleHasOption

        return if (isPrivateSymbolsMode) {
            // private_symbols mode: accessible if PUBLIC, or within same block
            if (visibility == Visibility.PUBLIC || isAccessWithinSameBlock(identifier, definingBlock))
                null
            else {
                val kind = getSymbolKind(stmt)
                "$kind '${nameInSource.joinToString(".")}' is not public"
            }
        } else {
            // default mode: accessible if NOT PRIVATE, or within same block
            if (visibility != Visibility.PRIVATE || isAccessWithinSameBlock(identifier, definingBlock))
                null
            else {
                val kind = getSymbolKind(stmt)
                "private $kind '${nameInSource.joinToString(".")}'"
            }
        }
    }

    private fun getSymbolKind(stmt: Statement): String {
        return when (stmt) {
            is VarDecl -> "variable"
            is Subroutine -> "subroutine"
            is StructDecl -> "struct"
            is Enumeration -> "enum"
            else -> "symbol"
        }
    }

    private fun isAccessWithinSameBlock(identifier: IdentifierReference, definingBlock: Block): Boolean {
        var node: Node = identifier
        while (node !is Block) {
            node = node.parent
            if (node is ParentSentinel)
                return false
        }
        return node === definingBlock
    }
}
