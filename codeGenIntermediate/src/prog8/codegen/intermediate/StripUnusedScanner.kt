package prog8.codegen.intermediate

/**
 * Text helpers for scanning inline assembly in the unused-code pruner, and for
 * checking backend-emitted assembly against pruned symbols.
 * Comments and double-quoted strings are stripped first, then identifier-like
 * tokens are matched. Purely local labels (leading dot, numeric-suffix locals)
 * are deliberately not matched.
 */
object StripUnusedScanner {
    private val tokenRegex = Regex("""(?<![A-Za-z0-9_.$?])[_?A-Za-z][A-Za-z0-9_.$?]*(?![A-Za-z0-9_.$?])""")
    private val labelDefRegex = Regex("""^([_?A-Za-z][A-Za-z0-9_.$?]*)\s*::?""")
    private val equateDefRegex = Regex("""^([_?A-Za-z][A-Za-z0-9_.$?]*)\s*=(?!=)""")
    private val equDefRegex = Regex("""^([_?A-Za-z][A-Za-z0-9_.$?]*)\s+equ\b""", RegexOption.IGNORE_CASE)
    private val dsDefRegex = Regex("""^([_?A-Za-z][A-Za-z0-9_.$?]*)\s+ds\.[bwl]\b""", RegexOption.IGNORE_CASE)
    private val dcDefRegex = Regex("""^([_?A-Za-z][A-Za-z0-9_.$?]*)\s+dc\.[bwl]\b""", RegexOption.IGNORE_CASE)
    private val dataDefRegex = Regex("""^([_?A-Za-z][A-Za-z0-9_.$?]*)\s+\.(?:byte|word|long|fill|text|asc)\b""", RegexOption.IGNORE_CASE)
    private val scopeDefRegex = Regex("""^([_?A-Za-z][A-Za-z0-9_.$?]*)\s+\.(?:proc|block)\b""", RegexOption.IGNORE_CASE)

    fun stripCommentsAndStrings(assembly: String): String {
        val result = StringBuilder(assembly.length)
        var inString = false
        var i = 0
        while(i < assembly.length) {
            val c = assembly[i]
            if(inString) {
                if(c == '\\' && i+1 < assembly.length) {
                    result.append("  ")
                    i += 2
                } else {
                    result.append(if(c == '\n') '\n' else ' ')
                    if(c == '"')
                        inString = false
                    i++
                }
            } else {
                when(c) {
                    '"' -> {
                        inString = true
                        result.append(' ')
                        i++
                    }
                    ';' -> {
                        while(i < assembly.length && assembly[i] != '\n') {
                            result.append(' ')
                            i++
                        }
                    }
                    else -> {
                        result.append(c)
                        i++
                    }
                }
            }
        }
        return result.toString()
    }

    /** Symbols defined as labels, equates, BSS storage, or .proc/.block scopes in the assembly text. */
    fun definedSymbols(assembly: String): List<String> {
        val result = LinkedHashSet<String>()
        stripCommentsAndStrings(assembly).lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if(line.isNotEmpty()) {
                val name = labelDefRegex.find(line)?.groupValues?.get(1)
                    ?: equateDefRegex.find(line)?.groupValues?.get(1)
                    ?: dsDefRegex.find(line)?.groupValues?.get(1)
                    ?: dcDefRegex.find(line)?.groupValues?.get(1)
                    ?: dataDefRegex.find(line)?.groupValues?.get(1)
                    ?: equDefRegex.find(line)?.groupValues?.get(1)
                    ?: scopeDefRegex.find(line)?.groupValues?.get(1)
                if(name != null)
                    result += name
            }
        }
        return result.toList()
    }

    /** Identifier-like tokens referenced by the assembly text. */
    fun referencedTokens(assembly: String): List<String> =
        tokenRegex.findAll(stripCommentsAndStrings(assembly)).mapTo(LinkedHashSet()) { it.value }.toList()
}
