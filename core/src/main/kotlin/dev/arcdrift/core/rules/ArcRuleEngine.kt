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

    class CompiledRuleSet private constructor(
        private val entries: List<Triple<BoundaryRule, CompiledPattern, CompiledPattern>>
    ) {
        companion object {
            internal fun from(rules: List<BoundaryRule>): CompiledRuleSet =
                CompiledRuleSet(rules.map { Triple(it, compilePattern(it.fromPattern), compilePattern(it.toPattern)) })
        }
        internal fun isEmpty(): Boolean = entries.isEmpty()
        internal fun evaluateEdge(
            nodeMap: Map<String, ArcNode>,
            sourceId: String,
            targetId: String,
            edgeId: String
        ): List<RuleViolation> {
            if (entries.isEmpty()) return emptyList()
            val srcNode = nodeMap[sourceId]
            val tgtNode = nodeMap[targetId]
            val violations = mutableListOf<RuleViolation>()
            for ((rule, fromMatcher, toMatcher) in entries) {
                if (!matchesNode(sourceId, srcNode, nodeMap, fromMatcher)) continue
                when (rule.policy) {
                    RulePolicy.FORBIDDEN -> {
                        if (matchesNode(targetId, tgtNode, nodeMap, toMatcher)) {
                            violations.add(
                                RuleViolation(
                                    ruleId = rule.id,
                                    ruleName = rule.name,
                                    policy = rule.policy,
                                    sourceNodeId = sourceId,
                                    targetNodeId = targetId,
                                    offendingEdgeId = edgeId,
                                    sourceFilePath = srcNode?.source?.filePath,
                                    sourceLine = srcNode?.source?.startLine,
                                    message = "Rule '${rule.name}' (${rule.id}) violated: '$sourceId' must not depend on '$targetId'. ${rule.rationale}".trim(),
                                    remediationHint = "Remove direct dependency from '${sourceId.substringAfterLast('.')}' to '${targetId.substringAfterLast('.')}' or route through an application service / domain port interface."
                                )
                            )
                        }
                    }
                    RulePolicy.MUST_DEPEND_VIA_INTERFACE -> {
                        if (matchesNode(targetId, tgtNode, nodeMap, toMatcher) && tgtNode?.kind != NodeKind.INTERFACE) {
                            violations.add(
                                RuleViolation(
                                    ruleId = rule.id,
                                    ruleName = rule.name,
                                    policy = rule.policy,
                                    sourceNodeId = sourceId,
                                    targetNodeId = targetId,
                                    offendingEdgeId = edgeId,
                                    sourceFilePath = srcNode?.source?.filePath,
                                    sourceLine = srcNode?.source?.startLine,
                                    message = "Rule '${rule.name}' (${rule.id}) violated: '$sourceId' depends on concrete type '$targetId' instead of an interface. ${rule.rationale}".trim(),
                                    remediationHint = "Use `execute_deterministic_refactoring(EXTRACT_INTERFACE)` on '$targetId' and depend on the extracted interface."
                                )
                            )
                        }
                    }
                    RulePolicy.ALLOWED_ONLY -> {
                        val targetAllowed = matchesNode(targetId, tgtNode, nodeMap, toMatcher) ||
                            matchesNode(targetId, tgtNode, nodeMap, fromMatcher)
                        if (!targetAllowed) {
                            violations.add(
                                RuleViolation(
                                    ruleId = rule.id,
                                    ruleName = rule.name,
                                    policy = rule.policy,
                                    sourceNodeId = sourceId,
                                    targetNodeId = targetId,
                                    offendingEdgeId = edgeId,
                                    sourceFilePath = srcNode?.source?.filePath,
                                    sourceLine = srcNode?.source?.startLine,
                                    message = "Rule '${rule.name}' (${rule.id}) violated: '$sourceId' is only allowed to depend on '${rule.toPattern}', but depends on '$targetId'. ${rule.rationale}".trim(),
                                    remediationHint = "Remove unauthorized dependency on '$targetId'."
                                )
                            )
                        }
                    }
                }
            }
            return violations
        }
    }

    fun compileRules(rules: List<BoundaryRule>): CompiledRuleSet = CompiledRuleSet.from(rules)

    fun evaluateSingleEdge(
        compiledRules: CompiledRuleSet,
        nodeMap: Map<String, ArcNode>,
        sourceId: String,
        targetId: String,
        edgeId: String = "inspection-check"
    ): List<RuleViolation> = compiledRules.evaluateEdge(nodeMap, sourceId, targetId, edgeId)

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

        val edgesBySource = structuralEdges.groupBy { it.sourceId }
        val matchingIdsByPattern = HashMap<String, Set<String>>()
        fun matchingIdsFor(pattern: String): Set<String> =
            matchingIdsByPattern.getOrPut(pattern.trim()) {
                val compiled = compilePattern(pattern)
                allEndpointIds.filterTo(LinkedHashSet()) { id ->
                    matchesNode(id, nodeMap[id], nodeMap, compiled)
                }
            }

        for (rule in rules) {
            val fromMatchingIds = matchingIdsFor(rule.fromPattern)
            val toMatchingIds = matchingIdsFor(rule.toPattern)

            when (rule.policy) {
                RulePolicy.FORBIDDEN -> {
                    for (srcId in fromMatchingIds) {
                        val srcNode = nodeMap[srcId]
                        for (edge in edgesBySource[srcId].orEmpty()) {
                            if (edge.targetId in toMatchingIds) {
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
                }

                RulePolicy.MUST_DEPEND_VIA_INTERFACE -> {
                    for (srcId in fromMatchingIds) {
                        val srcNode = nodeMap[srcId]
                        for (edge in edgesBySource[srcId].orEmpty()) {
                            if (edge.targetId in toMatchingIds) {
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
                }

                RulePolicy.ALLOWED_ONLY -> {
                    // Any outgoing edge from a node matching `fromPattern` must target a node matching `toPattern` (or stay within `fromPattern`)
                    for (srcId in fromMatchingIds) {
                        val srcNode = nodeMap[srcId]
                        for (edge in edgesBySource[srcId].orEmpty()) {
                            val targetAllowed = edge.targetId in toMatchingIds || edge.targetId in fromMatchingIds
                            if (!targetAllowed) {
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
        val regex: Regex?,
        val isUnqualifiedSimplePattern: Boolean,
        val linearMatcher: ((String) -> Boolean)? = null
    ) {
        fun matches(input: String): Boolean = linearMatcher?.invoke(input) ?: regex!!.matches(input)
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
        } else {
            val visitedParents = mutableSetOf(nodeId)
            var parentId: String? = nodeId.substringBeforeLast('.', "").ifEmpty { null }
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
        val linear = if (countWildcards(raw) > 2) buildLinearDotMatcher(raw) else null
        val regex = if (linear == null) patternToRegex(raw) else null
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

        fun matchLinear(text: String): Boolean =
            matchWithDotDotNfa(tokens, text, optionalLeadingPrefix, optionalTrailingSuffix)
        return ::matchLinear
    }

    private fun matchWithDotDotNfa(
        tokens: List<DotToken>,
        text: String,
        optionalLeadingPrefix: Boolean,
        optionalTrailingSuffix: Boolean
    ): Boolean {
        val m = tokens.size
        val n = text.length
        var dp = BooleanArray(m + 1)
        var next = BooleanArray(m + 1)
        var inDotDot = BooleanArray(m)
        var nextInDotDot = BooleanArray(m)

        dp[0] = true
        for (j in 0 until m) {
            if (tokens[j] == DotToken.StarNonDot || tokens[j] == DotToken.AnyStar) {
                dp[j + 1] = dp[j]
            }
        }
        if (optionalTrailingSuffix && dp[m] && (n == 0 || text[0] == '.')) return true

        for (pos in 0 until n) {
            val ch = text[pos]
            next.fill(false)
            nextInDotDot.fill(false)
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
            // If leading `*.` is optional, a new match of `tokens` may start right after any `.`
            if (optionalLeadingPrefix && ch == '.') {
                next[0] = true
            }
            // Epsilon closure for StarNonDot / AnyStar
            for (j in 0 until m) {
                if (tokens[j] == DotToken.StarNonDot || tokens[j] == DotToken.AnyStar) {
                    if (next[j]) next[j + 1] = true
                }
            }
            if (optionalTrailingSuffix && next[m] && (pos + 1 == n || text[pos + 1] == '.')) {
                return true
            }
            val tmpDp = dp; dp = next; next = tmpDp
            val tmpDot = inDotDot; inDotDot = nextInDotDot; nextInDotDot = tmpDot
        }
        return dp[m]
    }

    private val tripleStarRegex = Regex("\\*{3,}")
    private val tripleDotRegex = Regex("\\.{3,}")

    private fun collapseWildcards(input: String): String {
        return input
            .replace(tripleStarRegex, "**")
            .replace(tripleDotRegex, "..")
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
