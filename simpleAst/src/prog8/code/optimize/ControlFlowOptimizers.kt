package prog8.code.optimize

import prog8.code.ast.*
import prog8.code.core.DataType
import prog8.code.core.IErrorReporter
import prog8.code.core.Position

/**
 * Control flow optimizations.
 * Handles if/else, when statements, and conditional branches.
 */
internal object ControlFlowOptimizers {

    /**
     * Optimizes conditional expressions with constant conditions.
     * if true {A} else {B} -> A
     * if false {A} else {B} -> B
     */
    fun optimizeConditionalExpressions(program: PtProgram): Int {
        val toOptimize = mutableListOf<Triple<PtIfElse, Boolean, PtNode>>()

        walkAst(program) { node: PtNode, _: Int ->
            if (node is PtIfElse) {
                val condition = node.condition
                val trueConst = condition.asConstValue()

                // if true { A } else { B } -> A
                if (trueConst == 1.0 || (condition is PtBool && condition.value)) {
                    toOptimize.add(Triple(node, true, node.parent))
                }
                // if false { A } else { B } -> B
                else if (trueConst == 0.0 || (condition is PtBool)) {
                    toOptimize.add(Triple(node, false, node.parent))
                }
            }
            true
        }

        var changes = 0
        for ((node, takeTrue, parent) in toOptimize) {
            val index = parent.children.indexOf(node)
            if (index == -1) continue

            parent.removeChildAt(index)
            val scope = if (takeTrue) node.ifScope else node.elseScope
            // Insert the scope statements in reverse order to maintain order
            scope.children.reversed().forEach { stmt ->
                parent.add(index, stmt)
                stmt.parent = parent
            }
            changes++
        }
        return changes
    }

    /**
     * Optimizes if-expressions with constant conditions.
     * if true then A else B -> A
     * if false then A else B -> B
     */
    fun optimizeConstantIfExpressions(program: PtProgram): Int {
        val toOptimize = mutableListOf<Pair<PtIfExpression, PtExpression>>()

        walkAst(program) { node: PtNode, _: Int ->
            if (node is PtIfExpression) {
                val condition = node.condition.asConstValue()
                if (condition != null) {
                    val selected = if (condition != 0.0) node.truevalue else node.falsevalue
                    toOptimize.add(node to selected)
                }
            }
            true
        }

        var changes = 0
        for ((node, selected) in toOptimize) {
            val parent = node.parent
            val index = parent.children.indexOf(node)
            if (index == -1) continue
            parent.setChild(index, selected)
            changes++
        }
        return changes
    }

    /**
     * Optimizes dead conditional branches in when statements.
     */
    fun optimizeDeadConditionalBranches(program: PtProgram): Int {
        val toOptimize = mutableListOf<PtWhen>()

        walkAst(program) { node: PtNode, _: Int ->
            if (node is PtWhen) {
                val choices = node.choices.children
                // If we have a when with only an else choice, convert to if-else or just the else block
                if (choices.size == 1 && choices[0] is PtWhenChoice && (choices[0] as PtWhenChoice).isElse) {
                    toOptimize.add(node)
                }
            }
            true
        }

        var changes = 0
        for (node in toOptimize) {
            if (!node.parent.children.contains(node)) continue
            
            val elseChoice = node.choices.children[0] as PtWhenChoice
            val index = node.parent.children.indexOf(node)
            val parent = node.parent
            parent.removeChildAt(index)
            // Insert the else part statements
            elseChoice.statements.children.reversed().forEach { stmt ->
                parent.add(index, stmt)
                stmt.parent = parent
            }
            changes++
        }
        return changes
    }

    /**
     * Simplifies single-choice when statements to if-else.
     */
    fun optimizeSingleWhens(program: PtProgram, errors: IErrorReporter): Int {
        val toOptimize = mutableListOf<PtWhen>()

        walkAst(program) { node: PtNode, _: Int ->
            if(node is PtWhen && node.choices.children.size==2) {
                val choice1 = node.choices.children[0] as PtWhenChoice
                val choice2 = node.choices.children[1] as PtWhenChoice
                if(choice1.isElse && choice2.values.children.size==1 || choice2.isElse && choice1.values.children.size==1) {
                    toOptimize.add(node)
                }
            }
            true
        }

        var changes = 0
        for (node in toOptimize) {
            if (!node.parent.children.contains(node)) continue
            
            val choice1 = node.choices.children[0] as PtWhenChoice
            val choice2 = node.choices.children[1] as PtWhenChoice
            
            // Only report for real user-written when statements; the defer-dispatch
            // machinery generates synthetic whens with a DUMMY position, and telling the
            // user to simplify a when they never wrote is confusing noise.
            if (node.position !== Position.DUMMY)
                errors.info("when can be simplified into an if-else", node.position)
            val truescope: PtNodeGroup
            val elsescope: PtNodeGroup
            val comparisonValue: PtNumber
            if (choice1.isElse) {
                truescope = choice2.statements
                elsescope = choice1.statements
                comparisonValue = choice2.values.children.single() as PtNumber
            } else {
                truescope = choice1.statements
                elsescope = choice2.statements
                comparisonValue = choice1.values.children.single() as PtNumber
            }
            val ifelse = PtIfElse(node.position)
            val condition = PtBinaryExpression("==", DataType.BOOL, node.position)
            condition.add(node.value)
            condition.add(comparisonValue)
            ifelse.add(condition)
            ifelse.add(truescope)
            ifelse.add(elsescope)
            ifelse.parent = node.parent
            val index = node.parent.children.indexOf(node)
            node.parent.setChild(index, ifelse)
            changes++
        }
        return changes
    }

    /**
     * Removes negated conditions from if-else statements (when there is an else part) and
     * if-expressions by swapping their branches, which the code generators require.
     */
    fun normalizeNegatedConditions(program: PtProgram) {
        // Mutates in place inside the walk callback, unlike the collect-then-mutate passes
        // above: this is safe because walkAst fully runs the callback before descending into
        // children, and the while loop collapses nested nots before that descent happens.
        walkAst(program) { node, _ ->
            when (node) {
                is PtIfElse -> {
                    if (node.hasElse()) {
                        var condition = node.condition
                        while (true) {
                            val inner = unwrapCasts(condition)
                            if (inner !is PtPrefix || inner.operator != "not")
                                break
                            val ifScope = node.ifScope
                            val elseScope = node.elseScope
                            node.setChild(0, inner.value)
                            node.setChild(1, elseScope)
                            node.setChild(2, ifScope)
                            condition = inner.value
                        }
                    }
                }
                is PtIfExpression -> {
                    var condition = node.condition
                    while (true) {
                        val inner = unwrapCasts(condition)
                        if (inner !is PtPrefix || inner.operator != "not")
                            break
                        val truevalue = node.truevalue
                        val falsevalue = node.falsevalue
                        node.setChild(0, inner.value)
                        node.setChild(1, falsevalue)
                        node.setChild(2, truevalue)
                        condition = inner.value
                    }
                }
                else -> {}
            }
            true
        }
    }

    private fun unwrapCasts(expr: PtExpression): PtExpression {
        var e = expr
        while (e is PtTypeCast)
            e = e.value
        return e
    }
}
