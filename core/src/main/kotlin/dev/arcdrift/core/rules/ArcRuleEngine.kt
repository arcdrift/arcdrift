package dev.arcdrift.core.rules

import dev.arcdrift.core.model.*
import kotlinx.serialization.Serializable

/**
 * Represents a concrete violation of a [BoundaryRule] discovered in an [ArcGraph].
 */
@Serializable
data class RuleViolation(
    val ruleId: String,
    val ruleName: String,
    val policy: RulePolicy,
    val sourceNodeId: String,
    val targetNodeId: String,
    val offendingEdgeId: String,
    val sourceFilePath: String? = null,
    val sourceLine: Int? = null,
    val message: String,
    val remediationHint: String
)

/**
 * Evaluates declarative [BoundaryRule]s against an [ArcGraph].
 * Supports glob matching (`*`, `**`, `..`) on node IDs, ancestor containers, and `@Stereotype` annotations.
 */
object ArcRuleEngine {

    fun evaluate(graph: ArcGraph, extraRules: List<BoundaryRule> = emptyList()): List<RuleViolation> {
        val rules = (graph.rules + extraRules).distinctBy { it.id }
        if (rules.isEmpty()) return emptyList()

        val nodeMap = graph.nodeMap()
        val removedNodeIds = graph.nodes
            .filter { it.diffStatus == DiffStatus.REMOVED }
            .map { it.id }
            .toSet()
        val structuralEdges = graph.edges.filter {
            it.kind != EdgeKind.FORBIDDEN_RULE &&
                it.diffStatus != DiffStatus.REMOVED &&
                it.sourceId !in removedNodeIds &&
                it.targetId !in removedNodeIds
        }
        val violations = mutableListOf<RuleViolation>()

        val allEndpointIds = buildSet {
            for (n in graph.nodes) {
                if (n.diffStatus != DiffStatus.REMOVED) add(n.id)
            }
            for (e in structuralEdges) {
                add(e.sourceId)
                add(e.targetId)
            }
        }

        for (rule in rules) {
            val fromMatcher = compilePattern(rule.fromPattern)
            val toMatcher = compilePattern(rule.toPattern)
            val fromMatchingIds = allEndpointIds.filterTo(HashSet()) { id ->
                matchesNode(id, nodeMap[id], nodeMap, fromMatcher)
            }
            val toMatchingIds = allEndpointIds.filterTo(HashSet()) { id ->
                matchesNode(id, nodeMap[id], nodeMap, toMatcher)
            }

            when (rule.policy) {
                RulePolicy.FORBIDDEN -> {
                    for (edge in structuralEdges) {
                        if (edge.sourceId in fromMatchingIds && edge.targetId in toMatchingIds) {
                            val srcNode = nodeMap[edge.sourceId]
                            violations.add(
                                RuleViolation(
                                    ruleId = rule.id,
                                    ruleName = rule.name,
                                    policy = rule.policy,
                                    sourceNodeId = edge.sourceId,
                                    targetNodeId = edge.targetId,
                                    offendingEdgeId = edge.id,
                                    sourceFilePath = srcNode?.source?.filePath,
                                    sourceLine = srcNode?.source?.startLine,
                                    message = "Rule '${rule.name}' (${rule.id}) violated: '${edge.sourceId}' must not depend on '${edge.targetId}'. ${rule.rationale}".trim(),
                                    remediationHint = "Remove direct dependency from '${edge.sourceId.substringAfterLast('.')}' to '${edge.targetId.substringAfterLast('.')}' or route through an application service / domain port interface."
                                )
                            )
                        }
                    }
                }

                RulePolicy.MUST_DEPEND_VIA_INTERFACE -> {
                    for (edge in structuralEdges) {
                        if (edge.sourceId in fromMatchingIds && edge.targetId in toMatchingIds) {
                            val srcNode = nodeMap[edge.sourceId]
                            val tgtNode = nodeMap[edge.targetId]
                            val isTargetInterface = tgtNode?.kind == NodeKind.INTERFACE
                            if (!isTargetInterface) {
                                violations.add(
                                    RuleViolation(
                                        ruleId = rule.id,
                                        ruleName = rule.name,
                                        policy = rule.policy,
                                        sourceNodeId = edge.sourceId,
                                        targetNodeId = edge.targetId,
                                        offendingEdgeId = edge.id,
                                        sourceFilePath = srcNode?.source?.filePath,
                                        sourceLine = srcNode?.source?.startLine,
                                        message = "Rule '${rule.name}' (${rule.id}) violated: '${edge.sourceId}' depends on concrete type '${edge.targetId}' instead of an interface. ${rule.rationale}".trim(),
                                        remediationHint = "Use `execute_deterministic_refactoring(EXTRACT_INTERFACE)` on '${edge.targetId}' and depend on the extracted interface."
                                    )
                                )
                            }
                        }
                    }
                }

                RulePolicy.ALLOWED_ONLY -> {
                    // Any outgoing edge from a node matching `fromPattern` must target a node matching `toPattern` (or stay within `fromPattern`)
                    for (edge in structuralEdges) {
                        if (edge.sourceId in fromMatchingIds) {
                            val targetAllowed = edge.targetId in toMatchingIds || edge.targetId in fromMatchingIds
                            if (!targetAllowed) {
                                val srcNode = nodeMap[edge.sourceId]
                                violations.add(
                                    RuleViolation(
                                        ruleId = rule.id,
                                        ruleName = rule.name,
                                        policy = rule.policy,
                                        sourceNodeId = edge.sourceId,
                                        targetNodeId = edge.targetId,
                                        offendingEdgeId = edge.id,
                                        sourceFilePath = srcNode?.source?.filePath,
                                        sourceLine = srcNode?.source?.startLine,
                                        message = "Rule '${rule.name}' (${rule.id}) violated: '${edge.sourceId}' is only allowed to depend on '${rule.toPattern}', but depends on '${edge.targetId}'. ${rule.rationale}".trim(),
                                        remediationHint = "Remove unauthorized dependency on '${edge.targetId}'."
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }

        return violations
    }

    /**
     * Marks any nodes and edges involved in [RuleViolation]s with `DiffStatus.VIOLATION`
     * and attaches human-readable violation descriptions to `violations`.
     */
    fun annotateViolations(graph: ArcGraph, violations: List<RuleViolation>): ArcGraph {
        val violationsByEdgeId = violations.groupBy { it.offendingEdgeId }
        val nodeViolationReasons = linkedMapOf<String, MutableList<String>>()
        for (v in violations) {
            val srcShort = v.sourceNodeId.substringAfterLast('.')
            val tgtShort = v.targetNodeId.substringAfterLast('.')
            nodeViolationReasons
                .getOrPut(v.sourceNodeId) { mutableListOf() }
                .add("[${v.ruleId}] ${v.ruleName}: '$srcShort' -> '$tgtShort' is ${v.policy.name}")
            nodeViolationReasons
                .getOrPut(v.targetNodeId) { mutableListOf() }
                .add("[${v.ruleId}] Illegal dependency from '$srcShort' (${v.ruleName})")
        }

        return graph.copy(
            nodes = graph.nodes.map { n ->
                val nonRuleViolations = n.violations.filterNot(::isRuleViolationSummary)
                val reasons = nodeViolationReasons[n.id].orEmpty()
                val mergedViolations = (nonRuleViolations + reasons).distinct()
                val nextStatus = when {
                    mergedViolations.isNotEmpty() -> DiffStatus.VIOLATION
                    n.diffStatus == DiffStatus.VIOLATION && n.violations.isNotEmpty() -> DiffStatus.UNCHANGED
                    else -> n.diffStatus
                }
                n.copy(
                    diffStatus = nextStatus,
                    violations = mergedViolations
                )
            },
            edges = graph.edges.map { e ->
                val nonRuleViolations = e.violations.filterNot { it.startsWith("Rule '") }
                val edgeViolations = violationsByEdgeId[e.id].orEmpty()
                val mergedViolations = (nonRuleViolations + edgeViolations.map { it.message }).distinct()
                if (edgeViolations.isNotEmpty()) {
                    val reasons = edgeViolations.map { "[${it.ruleId}] ${it.ruleName}" }
                    e.copy(
                        diffStatus = DiffStatus.VIOLATION,
                        label = e.label ?: reasons.first(),
                        violations = mergedViolations
                    )
                } else {
                    val nextStatus = if (mergedViolations.isEmpty() && e.diffStatus == DiffStatus.VIOLATION && e.violations.isNotEmpty()) {
                        DiffStatus.UNCHANGED
                    } else {
                        e.diffStatus
                    }
                    val cleanedLabel = if (e.label != null && isRuleEdgeLabel(e.label, e.violations)) null else e.label
                    e.copy(
                        diffStatus = nextStatus,
                        label = cleanedLabel,
                        violations = mergedViolations
                    )
                }
            }
        )
    }

    private fun isRuleViolationSummary(text: String): Boolean {
        if (!text.startsWith("[")) return false
        val closeIdx = text.indexOf("] ")
        if (closeIdx <= 1) return false
        val body = text.substring(closeIdx + 2)
        return body.contains(": '") || body.startsWith("Illegal dependency from '") || body.startsWith("Required dependency ")
    }

    private fun isRuleEdgeLabel(label: String, previousViolations: List<String>): Boolean {
        if (!label.startsWith("[")) return false
        val closeIdx = label.indexOf("] ")
        if (closeIdx <= 1) return false
        val ruleId = label.substring(1, closeIdx)
        return ruleId.isNotBlank() && previousViolations.any { it.startsWith("Rule '") && it.contains("($ruleId)") }
    }

    private data class CompiledPattern(
        val regex: Regex,
        val isUnqualifiedSimplePattern: Boolean,
        val linearMatcher: ((String) -> Boolean)? = null
    ) {
        fun matches(input: String): Boolean = linearMatcher?.invoke(input) ?: regex.matches(input)
    }

    private fun matchesNode(
        nodeId: String,
        node: ArcNode?,
        nodeMap: Map<String, ArcNode>,
        compiled: CompiledPattern
    ): Boolean {
        if (compiled.matches(nodeId)) return true
        if (compiled.isUnqualifiedSimplePattern && compiled.matches(nodeId.substringAfterLast('.'))) return true
        if (node != null) {
            if (compiled.matches(node.label)) return true
            if (node.stereotypes.any { compiled.matches(it) }) return true
            val visitedParents = mutableSetOf(node.id)
            var parentId = node.parentId
            while (parentId != null && visitedParents.add(parentId)) {
                if (compiled.matches(parentId)) return true
                parentId = nodeMap[parentId]?.parentId
            }
        }
        return false
    }

    private fun compilePattern(glob: String): CompiledPattern {
        val raw = glob.trim()
        val isSimple = !raw.contains('.') && !raw.startsWith("@")
        val regex = patternToRegex(raw)
        val linear = if (countWildcards(raw) > 2) buildLinearDotMatcher(raw) else null
        return CompiledPattern(regex, isSimple, linear)
    }

    private fun countWildcards(s: String): Int {
        var count = 0
        var i = 0
        while (i < s.length) {
            if (s[i] == '*' || (s[i] == '.' && i + 1 < s.length && s[i + 1] == '.')) {
                count++
                while (i + 1 < s.length && (s[i + 1] == '*' || s[i + 1] == '.')) i++
            }
            i++
        }
        return count
    }

    private sealed interface DotToken {
        data class Literal(val ch: Char) : DotToken
        data object AnyNonDot : DotToken
        data object StarNonDot : DotToken
        data object AnyStar : DotToken
        data object DotDot : DotToken
    }

    private fun buildLinearDotMatcher(glob: String): (String) -> Boolean {
        var normalized = collapseWildcards(glob.trim())
        if (normalized in setOf("*", "**", "..", "*.", ".*", "**.", ".**", "..*", "*..", "*..*")) {
            return { true }
        }
        if (normalized.startsWith("*..")) normalized = "*." + normalized.removePrefix("*..")
        else if (normalized.startsWith("..")) normalized = "*." + normalized.removePrefix("..")
        else if (normalized.startsWith("**.")) normalized = "*." + normalized.removePrefix("**.")
        if (normalized.endsWith("..*")) normalized = normalized.removeSuffix("..*") + ".*"
        else if (normalized.endsWith("..")) normalized = normalized.removeSuffix("..") + ".*"
        else if (normalized.endsWith(".**")) normalized = normalized.removeSuffix(".**") + ".*"

        val optionalLeadingPrefix = normalized.startsWith("*.")
        if (optionalLeadingPrefix) normalized = normalized.removePrefix("*.")
        val optionalTrailingSuffix = normalized.endsWith(".*")
        if (optionalTrailingSuffix) normalized = normalized.removeSuffix(".*")
        if (normalized.isEmpty() || normalized == "*" || normalized == "**") return { true }

        val tokens = mutableListOf<DotToken>()
        if (optionalLeadingPrefix) {
            tokens.add(DotToken.DotDot) // handled below via prefix check, or use DotDot-like optional prefix
        }
        var i = 0
        while (i < normalized.length) {
            when (val c = normalized[i]) {
                '.' -> {
                    if (i + 1 < normalized.length && normalized[i + 1] == '.') {
                        tokens.add(DotToken.DotDot)
                        i++
                    } else {
                        tokens.add(DotToken.Literal('.'))
                    }
                }
                '*' -> {
                    if (i + 1 < normalized.length && normalized[i + 1] == '*') {
                        tokens.add(DotToken.AnyStar)
                        i++
                    } else {
                        tokens.add(DotToken.StarNonDot)
                    }
                }
                '?' -> tokens.add(DotToken.AnyNonDot)
                else -> tokens.add(DotToken.Literal(c))
            }
            i++
        }
        val coreTokens = if (optionalLeadingPrefix) tokens.drop(1) else tokens

        fun matchLinear(text: String): Boolean {
            // Build NFA state count where DotDot has 2 states: matched '.' (can advance) or inside '.*.'
            val starts = mutableListOf(0)
            if (optionalLeadingPrefix) {
                for (k in text.indices) {
                    if (text[k] == '.') starts.add(k + 1)
                }
            }
            val ends = mutableListOf(text.length)
            if (optionalTrailingSuffix) {
                for (k in text.indices) {
                    if (text[k] == '.') ends.add(k)
                }
            }
            for (s in starts) {
                for (e in ends) {
                    if (s <= e && matchWithDotDotNfa(coreTokens, text, s, e)) return true
                }
            }
            return false
        }
        return ::matchLinear
    }

    private fun matchWithDotDotNfa(tokens: List<DotToken>, text: String, start: Int, end: Int): Boolean {
        val m = tokens.size
        var dp = BooleanArray(m + 1)
        var inDotDot = BooleanArray(m)
        dp[0] = true
        for (j in 0 until m) {
            if (tokens[j] == DotToken.StarNonDot || tokens[j] == DotToken.AnyStar) {
                dp[j + 1] = dp[j]
            }
        }
        for (pos in start until end) {
            val ch = text[pos]
            val next = BooleanArray(m + 1)
            val nextInDotDot = BooleanArray(m)
            for (j in 0 until m) {
                when (val tok = tokens[j]) {
                    is DotToken.Literal -> if (dp[j] && ch.equals(tok.ch, ignoreCase = true)) next[j + 1] = true
                    DotToken.AnyNonDot -> if (dp[j] && ch != '.') next[j + 1] = true
                    DotToken.StarNonDot -> {
                        if (dp[j + 1] && ch != '.') next[j + 1] = true
                    }
                    DotToken.AnyStar -> {
                        if (dp[j + 1]) next[j + 1] = true
                    }
                    DotToken.DotDot -> {
                        if (dp[j] && ch == '.') {
                            next[j + 1] = true
                            nextInDotDot[j] = true
                        }
                        if (inDotDot[j]) {
                            nextInDotDot[j] = true
                            if (ch == '.') next[j + 1] = true
                        }
                    }
                }
            }
            // Epsilon closure for StarNonDot / AnyStar
            for (j in 0 until m) {
                if (tokens[j] == DotToken.StarNonDot || tokens[j] == DotToken.AnyStar) {
                    if (next[j]) next[j + 1] = true
                }
            }
            dp = next
            inDotDot = nextInDotDot
        }
        return dp[m]
    }

    private fun collapseWildcards(input: String): String {
        return input
            .replace(Regex("\\*{3,}"), "**")
            .replace(Regex("\\.{3,}"), "..")
    }

    internal fun patternToRegex(glob: String): Regex {
        var normalized = collapseWildcards(glob.trim())
        if (normalized in setOf("*", "**", "..", "*.", ".*", "**.", ".**", "..*", "*..", "*..*")) {
            return Regex("^.*$", RegexOption.IGNORE_CASE)
        }
        // Support ArchUnit-style `..`, `..*`, `*..`, and `**` package boundary wildcards
        if (normalized.startsWith("*..")) {
            normalized = "*." + normalized.removePrefix("*..")
        } else if (normalized.startsWith("..")) {
            normalized = "*." + normalized.removePrefix("..")
        } else if (normalized.startsWith("**.")) {
            normalized = "*." + normalized.removePrefix("**.")
        }
        if (normalized.endsWith("..*")) {
            normalized = normalized.removeSuffix("..*") + ".*"
        } else if (normalized.endsWith("..")) {
            normalized = normalized.removeSuffix("..") + ".*"
        } else if (normalized.endsWith(".**")) {
            normalized = normalized.removeSuffix(".**") + ".*"
        }

        val optionalLeadingPrefix = normalized.startsWith("*.")
        if (optionalLeadingPrefix) {
            normalized = normalized.removePrefix("*.")
        }
        val optionalTrailingSuffix = normalized.endsWith(".*")
        if (optionalTrailingSuffix) {
            normalized = normalized.removeSuffix(".*")
        }

        if (normalized.isEmpty() || normalized == "*" || normalized == "**") {
            return Regex("^.*$", RegexOption.IGNORE_CASE)
        }

        val sb = StringBuilder("^")
        if (optionalLeadingPrefix) {
            sb.append("(?:.*\\.)?")
        }
        var i = 0
        while (i < normalized.length) {
            when (val c = normalized[i]) {
                '.' -> {
                    if (i + 1 < normalized.length && normalized[i + 1] == '.') {
                        // ArchUnit `..` between segments matches `.` or `.any.nested.pkg.`
                        sb.append("\\.(?:.*\\.)?")
                        i++
                    } else {
                        sb.append("\\.")
                    }
                }
                '*' -> {
                    if (i + 1 < normalized.length && normalized[i + 1] == '*') {
                        sb.append(".*")
                        i++
                    } else {
                        // Single `*` matches within a single package/identifier segment (`[^.]*`)
                        sb.append("[^.]*")
                    }
                }
                '?' -> sb.append("[^.]")
                '(', ')', '[', ']', '{', '}', '+', '^', '$', '|', '\\' -> {
                    sb.append('\\').append(c)
                }
                else -> sb.append(c)
            }
            i++
        }
        if (optionalTrailingSuffix) {
            sb.append("(?:\\..*)?")
        }
        sb.append("$")
        return Regex(sb.toString(), RegexOption.IGNORE_CASE)
    }
}
