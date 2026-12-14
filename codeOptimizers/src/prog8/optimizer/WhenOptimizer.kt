package prog8.optimizer

import prog8.ast.IStatementContainer
import prog8.ast.Node
import prog8.ast.ParentSentinel
import prog8.ast.Program
import prog8.ast.expressions.*
import prog8.ast.statements.*
import prog8.ast.walk.*
import prog8.code.core.CompilationOptions


class WhenOptimizer(private val program: Program,
                    private val options: CompilationOptions
) : AstWalker() {
    private val staleWhens = mutableSetOf<When>()

    val hasDeferredWhens get() = staleWhens.isNotEmpty()

    private fun markWhenAncestorsStale(start: Node) {
        var node = start
        while (node !is ParentSentinel) {
            if (node is When)
                staleWhens.add(node)
            node = node.parent
        }
    }

    override fun after(whenStmt: When, parent: Node): Iterable<AstModification> {
        if (whenStmt in staleWhens)
            return noModifications

        val constantValue = whenStmt.condition.constValue(program)?.number
        if(constantValue!=null) {
            // when condition is a constant
            var matchingChoice: WhenChoice? = null
            loop@ for(choice in whenStmt.choices) {
                for(value in choice.values ?: emptyList()) {
                    if(value.constValue(program)?.number == constantValue) {
                        matchingChoice = choice
                        break@loop
                    }
                }
            }
            if(matchingChoice==null)
                matchingChoice = whenStmt.choices.singleOrNull { it.values==null }
            if(matchingChoice!=null) {
                // get rid of the whole when-statement and just leave the matching choice
                markWhenAncestorsStale(parent)
                return listOf(AstReplaceNode(whenStmt, matchingChoice.statements, parent))
            }
        }

        val indexOffset = whenStmt.onGotoIndexOffset(program, options)
        if(indexOffset!=null) {
            // rewrite when into a on..goto , which is faster and also smaller for ~5+ cases
            var elseScope: AnonymousScope? = null
            var elseJump: Jump? = null
            val jumps = mutableListOf<Pair<Int, IdentifierReference>>()
            val choiceLabels = mutableMapOf<WhenChoice, String>()
            whenStmt.choices.forEach { choice ->
                if(choice.values==null) {
                    elseScope = choice.statements
                    elseJump = choice.statements.statements.singleOrNull() as? Jump
                } else {
                    val simpleJump = choice.statements.statements.singleOrNull() as? Jump
                    val simpleTarget = simpleJump?.target as? IdentifierReference
                    val generatedLabel = if(simpleTarget==null) {
                        program.makeLabel("whencase").also { choiceLabels[choice] = it }
                    } else null
                    val label = simpleTarget?.copy()
                        ?: IdentifierReference(listOf(requireNotNull(generatedLabel)), choice.position)
                    choice.values!!.forEach { value ->
                        jumps.add(value.constValue(program)!!.number.toInt() to label)
                    }
                }
            }
            if(choiceLabels.isNotEmpty() && parent !is Subroutine && parent !is Block)
                return noModifications

            val labelsByValue = jumps.associate { it.first to it.second.copy() }
            val span = jumps.maxOf { it.first } - indexOffset + 1
            val gapTarget = (elseJump?.target as? IdentifierReference)?.copy()
            val elseIsEmpty = elseScope?.statements?.isEmpty() ?: true
            val needsEndLabel = choiceLabels.isNotEmpty() || (span > jumps.size && elseIsEmpty && gapTarget==null)
            val endLabel = if(needsEndLabel) program.makeLabel("whenend", whenStmt.position) else null
            val gapLabel = if(span > jumps.size && gapTarget==null && !elseIsEmpty)
                program.makeLabel("ongotogap", whenStmt.position)
            else null
            val effectiveGapTarget = gapTarget
                ?: gapLabel?.let { IdentifierReference(listOf(it.name), it.position) }
                ?: endLabel?.let { IdentifierReference(listOf(it.name), it.position) }
            // the table spans the whole value range; a value that isn't a choice jumps to the else target.
            // every slot needs its own node instance, since a choice can cover several values
            val jumpLabels = (indexOffset..jumps.maxOf { it.first }).map {
                labelsByValue[it]?.copy() ?: requireNotNull(effectiveGapTarget).copy()
            }

            // the jump table is indexed from the lowest choice value upwards, and unsigned arithmetic
            // wraps so values below it simply fall out of the table's bounds check
            val indexExpr: Expression = if(indexOffset==0) whenStmt.condition
                else BinaryExpression(whenStmt.condition.copy(), "-", NumericLiteral.optimalInteger(indexOffset, whenStmt.position), whenStmt.position)

            // Put the gap target in the else body when one exists. When there is no else part
            // (or an empty one), generated case bodies follow the on..goto in place of it, so an
            // out-of-bounds value must jump to the end label instead of falling through to them.
            val elsePart = if(elseIsEmpty) {
                if(choiceLabels.isNotEmpty())
                    AnonymousScope(mutableListOf<Statement>(program.jumpLabel(requireNotNull(endLabel))), whenStmt.position)
                else
                    null
            } else {
                val s = requireNotNull(elseScope)
                val statements = (if(gapLabel==null) s.statements else listOf<Statement>(gapLabel) + s.statements).toMutableList()
                if(choiceLabels.isNotEmpty())
                    statements.add(program.jumpLabel(requireNotNull(endLabel)))
                AnonymousScope(statements, s.position)
            }
            val onGoto = OnGoto(false, indexExpr, jumpLabels, elsePart, whenStmt.position)
            val modifications = mutableListOf<AstModification>()
            var anchor: Statement = whenStmt
            choiceLabels.forEach { (choice, labelName) ->
                val label = Label(labelName, choice.position)
                modifications += AstInsert.after(anchor, label, parent as IStatementContainer)
                anchor = label
                choice.statements.statements.forEach { statement ->
                    modifications += AstInsert.after(anchor, statement, parent as IStatementContainer)
                    anchor = statement
                }
                val endJump = program.jumpLabel(requireNotNull(endLabel))
                modifications += AstInsert.after(anchor, endJump, parent as IStatementContainer)
                anchor = endJump
            }
            if(endLabel!=null)
                modifications += AstInsert.after(anchor, endLabel, parent as IStatementContainer)
            modifications += AstReplaceNode(whenStmt, onGoto, parent)
            markWhenAncestorsStale(parent)
            return modifications
        }

        return noModifications
    }
}
