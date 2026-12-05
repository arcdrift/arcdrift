package dev.arcdrift.core

import dev.arcdrift.core.analysis.TarjanCycleDetector
import dev.arcdrift.core.ast.TypeScriptAstParser
import dev.arcdrift.core.codec.ArcMermaidParser
import dev.arcdrift.core.codec.ArcMermaidSerializer
import dev.arcdrift.core.model.*
import dev.arcdrift.core.refactoring.InMemoryGraphRefactoringAdapter
import dev.arcdrift.core.refactoring.RefactoringCommand
import dev.arcdrift.core.rules.ArcRuleEngine
import dev.arcdrift.core.scanner.PolyglotRepoScanner
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

class HolisticAuditFixesRegressionTest {

    @Test
    fun `TarjanCycleDetector handles 4000-node cycle without StackOverflowError and large SCCs without quadratic stall`() {
        val count = 4_000
        val nodes = (0 until count).map { i ->
            ArcNode(id = "com.acme.Node$i", label = "Node$i", c4Level = C4Level.L3_COMPONENT, kind = NodeKind.CLASS)
        }
        val edges = (0 until count).map { i ->
            val next = (i + 1) % count
            ArcEdge(id = "e$i", sourceId = "com.acme.Node$i", targetId = "com.acme.Node$next", kind = EdgeKind.DEPENDS_ON)
        }
        val graph = ArcGraph(projectName = "deep-cycle", nodes = nodes, edges = edges)

        val cycles = TarjanCycleDetector.findCycles(graph)
        assertEquals(1, cycles.size)
        assertEquals(count, cycles.first().nodeIds.size)
        assertNotNull(cycles.first().recommendedBreakEdge)
    }

    @Test
    fun `ArcRuleEngine evaluates multi-wildcard dot-dot patterns in linear time without ReDoS`() {
        val rule = BoundaryRule(
            id = "no-deep-redos",
            name = "No deep path",
            policy = RulePolicy.FORBIDDEN,
            fromPattern = "a..b..c..d..e..f..g..h",
            toPattern = "com.target.."
        )
        val longNonMatchingId = "a." + (1..30).joinToString(".") { "b.c.d.e.f.g" } + ".z"
        val matchingId = "a.x.b.x.c.x.d.x.e.x.f.x.g.x.h"
        val graph = ArcGraph(
            projectName = "redos-test",
            nodes = listOf(
                ArcNode(longNonMatchingId, "NonMatch", C4Level.L3_COMPONENT, NodeKind.CLASS),
                ArcNode(matchingId, "Match", C4Level.L3_COMPONENT, NodeKind.CLASS),
                ArcNode("com.target.Service", "Service", C4Level.L3_COMPONENT, NodeKind.CLASS)
            ),
            edges = listOf(
                ArcEdge("e1", longNonMatchingId, "com.target.Service", EdgeKind.DEPENDS_ON),
                ArcEdge("e2", matchingId, "com.target.Service", EdgeKind.DEPENDS_ON)
            ),
            rules = listOf(rule)
        )

        val startMs = System.currentTimeMillis()
        val violations = ArcRuleEngine.evaluate(graph)
        val elapsedMs = System.currentTimeMillis() - startMs

        assertTrue(elapsedMs < 1_000, "Expected linear-time evaluation, took ${elapsedMs}ms")
        assertEquals(1, violations.size)
        assertEquals(matchingId, violations.single().sourceNodeId)
    }

    @Test
    fun `ArcMermaidSerializer and Parser round-trip ContractEndpoint targetHost and escape HTML in labels`() {
        val graph = ArcGraph(
            projectName = "roundtrip",
            nodes = listOf(
                ArcNode(
                    id = "ts.client.Api",
                    label = "Api<script>alert(1)</script>&Co",
                    c4Level = C4Level.L3_COMPONENT,
                    kind = NodeKind.TS_CLIENT,
                    contracts = listOf(
                        ContractEndpoint(
                            protocol = "REST",
                            methodOrAction = "GET",
                            pathOrTopic = "https://api.partner.example/v1/items",
                            role = "CONSUMER",
                            targetHost = "api.partner.example"
                        )
                    )
                )
            )
        )

        val mmd = ArcMermaidSerializer.serialize(graph)
        val nonDirectiveLines = mmd.lines().filterNot { it.trimStart().startsWith("%%") }
        assertFalse(nonDirectiveLines.any { it.contains("<script>") }, "Raw HTML script tag must be escaped in Mermaid label")
        assertTrue(mmd.contains("&lt;script&gt;alert(1)&lt;/script&gt;&amp;Co"))

        val parsed = ArcMermaidParser.parse(mmd)
        val parsedNode = parsed.nodes.single()
        assertEquals("api.partner.example", parsedNode.contracts.single().targetHost)
    }

    @Test
    fun `TypeScriptAstParser preserves Array and Promise union types without corrupting outer brackets`() {
        val tsSource = """
            export interface Foo { id: string; }
            export interface Bar { name: string; }
            export async function fetchEither(): Promise<Foo> | Promise<Bar> {
                return fetch('/api/either').then(r => r.json());
            }
            export interface Holder {
                items: Array<Foo> | Array<Bar>;
            }
        """.trimIndent()

        val ast = TypeScriptAstParser.parseTypeScriptFile(tsSource, isTsx = false)
        val holderFields = ast.types["Holder"].orEmpty()
        assertEquals("Array<Foo> | Array<Bar>", holderFields["items"])
        val consumer = ast.contracts.firstOrNull { it.pathOrTopic == "/api/either" }
        assertNotNull(consumer)
        assertNotEquals("Foo> | Promise<Bar", consumer!!.responseDto)
    }

    @Test
    fun `InMemoryGraphRefactoringAdapter refuses to overwrite unreadable architecture spec on GHOST_SPEC`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        val specFile = File(dir, "architecture.arc.mmd")
        val originalText = "flowchart TB\n  A[A]"
        specFile.writeText(originalText, Charsets.UTF_8)
        assertTrue(specFile.setReadable(false))
        try {
            val adapter = InMemoryGraphRefactoringAdapter(
                initialGraph = ArcGraph(projectName = "unreadable-spec-test"),
                rootDir = dir
            )
            val result = adapter.execute(
                RefactoringCommand.CreateNode(
                    fqName = "com.acme.FuturePort",
                    kind = "GHOST_SPEC"
                ),
                previewOnly = false
            )

            assertFalse(result.success)
            specFile.setReadable(true)
            assertEquals(originalText, specFile.readText(Charsets.UTF_8))
        } finally {
            specFile.setReadable(true)
        }
    }

    @Test
    fun `PolyglotRepoScanner does not overwrite colliding bare TS SDK method names`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        File(dir, "src/sdk/ordersSdk.ts").apply {
            parentFile.mkdirs()
            writeText(
                """
                export class OrdersSdk {
                    async list() { return fetch('/api/orders'); }
                }
                """.trimIndent()
            )
        }
        File(dir, "src/sdk/usersSdk.ts").apply {
            parentFile.mkdirs()
            writeText(
                """
                export class UsersSdk {
                    async list() { return fetch('/api/users'); }
                }
                """.trimIndent()
            )
        }
        File(dir, "src/ui/page.ts").apply {
            parentFile.mkdirs()
            writeText(
                """
                export interface PageModel { ok: boolean; }
                export async function loadPage() {
                    return list();
                }
                """.trimIndent()
            )
        }

        val graph = PolyglotRepoScanner.scanRepository(dir)
        val pageNode = graph.nodes.firstOrNull { it.id.endsWith("page") }
        assertNotNull(pageNode)
        // Ambiguous bare `list()` must not silently bind to whichever SDK happened to be scanned last
        assertTrue(pageNode!!.contracts.isEmpty(), "Expected ambiguous bare SDK call not to bind: ${pageNode.contracts}")
    }
}
