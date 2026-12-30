package dev.arcdrift.core.contracts

import dev.arcdrift.core.ast.PythonAstParser
import dev.arcdrift.core.ast.TypeScriptAstParser
import dev.arcdrift.core.model.ArcGraph
import dev.arcdrift.core.model.ArcNode
import dev.arcdrift.core.model.C4Level
import dev.arcdrift.core.model.ContractEndpoint
import dev.arcdrift.core.model.NodeKind
import dev.arcdrift.core.scanner.PolyglotRepoScanner
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PolyglotFalsePositiveRegressionTest {

    @Test
    fun `FastAPI include_router prefixes and TS base URL constants prevent cross-router collisions`() {
        val tempDir = Files.createTempDirectory("arcdrift-fastapi-prefix").toFile()
        try {
            File(tempDir, "backend/app/routers/items.py").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    from fastapi import APIRouter
                    from pydantic import BaseModel

                    router = APIRouter()

                    class ItemResponse(BaseModel):
                        id: str
                        name: str

                    @router.get("/{id}", response_model=ItemResponse)
                    async def get_item(id: str):
                        return {"id": id, "name": "x"}
                    """.trimIndent()
                )
            }
            File(tempDir, "backend/app/routers/users.py").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    from fastapi import APIRouter
                    from pydantic import BaseModel

                    router = APIRouter()

                    class UserResponse(BaseModel):
                        id: str
                        email: str

                    @router.get("/{id}", response_model=UserResponse)
                    async def get_user(id: str):
                        return {"id": id, "email": "a@b.c"}
                    """.trimIndent()
                )
            }
            File(tempDir, "backend/app/routers/mfa.py").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    from fastapi import APIRouter
                    from pydantic import BaseModel

                    router = APIRouter()

                    class MfaStatus(BaseModel):
                        enabled: bool

                    @router.get("/status", response_model=MfaStatus)
                    async def get_status():
                        return {"enabled": False}
                    """.trimIndent()
                )
            }
            File(tempDir, "backend/app/main.py").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    from fastapi import FastAPI
                    from app.routers import items, users
                    from app.routers.mfa import router as mfa_router

                    app = FastAPI()
                    app.include_router(items.router, prefix="/api/v1/items")
                    app.include_router(users.router, prefix="/api/v1/users")
                    app.include_router(mfa_router, prefix="/api/v1/auths/mfa")
                    """.trimIndent()
                )
            }
            File(tempDir, "web/src/lib/constants.ts").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    export const WEBUI_BASE_URL = '';
                    export const WEBUI_API_BASE_URL = `${'$'}{WEBUI_BASE_URL}/api/v1`;
                    """.trimIndent()
                )
            }
            File(tempDir, "web/src/lib/apis/items.ts").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    import { WEBUI_API_BASE_URL } from '../constants';

                    export interface ItemResponse {
                        id: string;
                        name: string;
                    }

                    export async function getItem(id: string): Promise<ItemResponse> {
                        const res = await fetch(`${'$'}{WEBUI_API_BASE_URL}/items/${'$'}{id}`);
                        return res.json();
                    }
                    """.trimIndent()
                )
            }
            File(tempDir, "web/src/lib/apis/mfa.ts").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    import { WEBUI_API_BASE_URL } from '../constants';

                    export interface MfaStatus {
                        enabled: boolean;
                    }

                    export async function getMfaStatus(): Promise<MfaStatus> {
                        const res = await fetch(`${'$'}{WEBUI_API_BASE_URL}/auths/mfa/status`);
                        return res.json();
                    }
                    """.trimIndent()
                )
            }

            val graph = PolyglotRepoScanner.scanRepository(tempDir)
            val result = PolyglotContractBridge.linkAndVerify(graph)
            assertTrue(result.violations.isEmpty(), "Expected no violations, got: ${result.violations}")

            val itemsNode = requireNotNull(graph.nodeMap()["py.backend.app.routers.items"])
            assertEquals("/api/v1/items/{id}", itemsNode.contracts.single().pathOrTopic)

            val mfaNode = requireNotNull(graph.nodeMap()["py.backend.app.routers.mfa"])
            assertEquals("/api/v1/auths/mfa/status", mfaNode.contracts.single().pathOrTopic)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `TypeScript ignores bare local request helpers and dynamic or shorthand method options`() {
        val tsSource = """
            async function request<T>(token: string, path: string, method = 'GET', body?: object): Promise<T> {
                const res = await fetch(`/api/v1/artifacts${'$'}{path}`, { method });
                return res.json();
            }

            export async function createArtifact(token: string) {
                return request(token, '/create', 'POST', { title: 'demo' });
            }

            export async function toggleBanner(image: File | null) {
                const res = await fetch('/api/v1/users/user/profile/banner', {
                    method: image ? 'POST' : 'DELETE'
                });
                return res.json();
            }

            export async function callWithClient() {
                return client.request({ url: '/api/v1/real', method: 'POST' });
            }
        """.trimIndent()

        val parsed = TypeScriptAstParser.parseTypeScriptFile(tsSource)
        assertEquals(1, parsed.contracts.size, "Expected only client.request contract, got: ${parsed.contracts}")
        assertEquals("POST", parsed.contracts.single().methodOrAction)
        assertEquals("/api/v1/real", parsed.contracts.single().pathOrTopic)
    }

    @Test
    fun `TypeScript singleCandidateDtoType only applies to single-endpoint files`() {
        val singleEndpointSource = """
            export interface UsageResponse {
                totals: number;
                period: string;
            }

            export async function getUsage() {
                const res = await fetch('/api/v1/usage');
                return res.json();
            }
        """.trimIndent()

        val multiEndpointSource = """
            export interface UsageResponse {
                totals: number;
                period: string;
            }

            export async function getUsage() {
                const res = await fetch('/api/v1/usage');
                return res.json();
            }

            export async function listUsers() {
                const res = await fetch('/api/v1/users');
                return res.json();
            }
        """.trimIndent()

        val singleParsed = TypeScriptAstParser.parseTypeScriptFile(singleEndpointSource)
        assertEquals("UsageResponse", singleParsed.contracts.single().responseDto)

        val multiParsed = TypeScriptAstParser.parseTypeScriptFile(multiEndpointSource)
        assertEquals(2, multiParsed.contracts.size)
        assertTrue(multiParsed.contracts.all { it.responseDto == null }, "Expected no DTO fan-out, got: ${multiParsed.contracts}")
    }

    @Test
    fun `Python filters ambiguous dict and redis get calls while preserving real HTTP calls and unknown concatenation origins`() {
        val pySource = """
            import requests

            def handle_socket(session, client, query_url):
                rooms = session.get("rooms")
                user = session.get("user")
                cached = client.get("comments_resources")
                dyn = client.get(f"{chat_id}-{message_id}")
                real_local = client.get("/api/v1/orders")
                real_ext = requests.get("https://api.example.com/v1/status")
                concat_unknown = requests.get(query_url.rstrip("/") + "/yacysearch.json")
                return rooms, user, cached, dyn, real_local, real_ext, concat_unknown
        """.trimIndent()

        val parsed = PythonAstParser.parsePythonFile(pySource)
        val paths = parsed.contracts.map { it.pathOrTopic }
        assertEquals(3, parsed.contracts.size, "Expected 3 REST contracts, got: $paths")
        assertTrue("/api/v1/orders" in paths)
        assertTrue("{base}/yacysearch.json" in paths)
        assertEquals("api.example.com", parsed.contracts.first { it.pathOrTopic == "/v1/status" }.targetHost)
    }

    @Test
    fun `ambiguous Python model names do not overwrite intra-file or imported DTOs across modules`() {
        val tempDir = Files.createTempDirectory("arcdrift-ambig-py-models").toFile()
        try {
            File(tempDir, "backend/models/messages.py").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    from pydantic import BaseModel

                    class MessageForm(BaseModel):
                        temp_id: str
                        content: str
                        reply_to_id: str
                    """.trimIndent()
                )
            }
            File(tempDir, "backend/routers/chats.py").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    from fastapi import APIRouter
                    from pydantic import BaseModel

                    router = APIRouter()

                    class MessageForm(BaseModel):
                        content: str
                        voice: dict | None = None

                    @router.post("/api/v1/chats/messages")
                    async def update_chat_message(form_data: MessageForm):
                        return {}
                    """.trimIndent()
                )
            }
            File(tempDir, "backend/routers/channels.py").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    from fastapi import APIRouter
                    from backend.models.messages import MessageForm

                    router = APIRouter()

                    @router.post("/api/v1/channels/messages")
                    async def post_channel_message(form_data: MessageForm):
                        return {}
                    """.trimIndent()
                )
            }

            val graph = PolyglotRepoScanner.scanRepository(tempDir)
            val chats = requireNotNull(graph.nodeMap()["py.backend.routers.chats"])
            assertEquals(setOf("content", "voice"), chats.contracts.single().requestDtoFields.keys)

            val channels = requireNotNull(graph.nodeMap()["py.backend.routers.channels"])
            assertTrue(
                channels.contracts.single().requestDtoFields.isEmpty(),
                "Imported colliding MessageForm should not pick up chats.py's fields"
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `Pydantic ConfigDict extra allow skips missing-field errors but still flags declared type mismatches`() {
        val tempDir = Files.createTempDirectory("arcdrift-extra-allow").toFile()
        try {
            File(tempDir, "backend/calendar.py").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    from fastapi import APIRouter
                    from pydantic import BaseModel, ConfigDict

                    router = APIRouter()

                    class CalendarEventModel(BaseModel):
                        model_config = ConfigDict(from_attributes=True, extra='allow')
                        id: str
                        count: int

                    @router.get("/api/v1/events/{id}", response_model=CalendarEventModel)
                    async def get_event(id: str):
                        return {}
                    """.trimIndent()
                )
            }
            File(tempDir, "web/okClient.ts").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    export interface CalendarEvent {
                        id: string;
                        count: number;
                        instance_id?: string;
                    }

                    export async function getEvent(id: string): Promise<CalendarEvent> {
                        const res = await fetch(`/api/v1/events/${'$'}{id}`);
                        return res.json();
                    }
                    """.trimIndent()
                )
            }
            File(tempDir, "web/badClient.ts").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    export interface BadCalendarEvent {
                        id: string;
                        count: string;
                        instance_id?: string;
                    }

                    export async function getBadEvent(id: string): Promise<BadCalendarEvent> {
                        const res = await fetch(`/api/v1/events/${'$'}{id}`);
                        return res.json();
                    }
                    """.trimIndent()
                )
            }

            val graph = PolyglotRepoScanner.scanRepository(tempDir)
            val result = PolyglotContractBridge.linkAndVerify(graph)
            assertEquals(1, result.violations.size, "Expected only the declared type mismatch violation, got: ${result.violations}")
            assertEquals("ts.web.badClient", result.violations.single().consumerNodeId)
            assertTrue(result.violations.single().missingOrMismatchedFields.any { it.startsWith("count ") })
            assertFalse(result.violations.single().missingOrMismatchedFields.any { it.startsWith("instance_id ") })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `typesCompatible handles Literal, TS string unions, SecretStr, Partial, Form suffix, forward refs, and inline objects`() {
        assertTrue(PolyglotContractBridge.typesCompatible("Literal['connecting', 'connected']", "'connecting' | 'connected'"))
        assertTrue(PolyglotContractBridge.typesCompatible("SecretStr | None", "string"))
        assertTrue(PolyglotContractBridge.typesCompatible("Optional[RealtimeConfigForm]", "Partial<RealtimeConfig>"))
        assertTrue(PolyglotContractBridge.typesCompatible("list['CalendarEventAttendeeModel']", "CalendarEventAttendeeModel[]"))
        assertTrue(PolyglotContractBridge.typesCompatible("UserResponse | None", "{ id: string; name: string } | null"))
        assertTrue(PolyglotContractBridge.typesCompatible("list[AccessGrantModel]", "{\n  id?: string;\n  permission: 'read' | 'write';\n}[]"))
        assertFalse(PolyglotContractBridge.typesCompatible("list[AccessGrantModel]", "{ id?: string }"))
    }

    @Test
    fun `linkAndVerify skips external and dynamic consumers while flagging real missing local routes and avoiding weak leaf matches`() {
        val producer = ArcNode(
            id = "py.backend.folders",
            label = "folders.py",
            c4Level = C4Level.L3_COMPONENT,
            kind = NodeKind.REST_CONTROLLER,
            contracts = listOf(
                ContractEndpoint(
                    protocol = "REST",
                    methodOrAction = "GET",
                    pathOrTopic = "/api/v1/folders/{id}/users",
                    role = "PRODUCER"
                )
            )
        )
        val pyConsumer = ArcNode(
            id = "py.backend.external",
            label = "external.py",
            c4Level = C4Level.L3_COMPONENT,
            kind = NodeKind.PYTHON_CONSUMER,
            contracts = listOf(
                ContractEndpoint("REST", "GET", "/res/v1/web/search", "CONSUMER", targetHost = "api.search.brave.com"),
                ContractEndpoint("REST", "POST", "{TAVILY_API_BASE_URL}/search", "CONSUMER"),
                ContractEndpoint("REST", "GET", "{self.api_url}/v1/health", "CONSUMER"),
                ContractEndpoint("REST", "GET", "{}/render", "CONSUMER"),
                ContractEndpoint("REST", "POST", "%s://%s:%s/query/service", "CONSUMER"),
                ContractEndpoint("REST", "GET", "%s/public/api/schema", "CONSUMER")
            )
        )
        val tsConsumer = ArcNode(
            id = "ts.web.client",
            label = "client.ts",
            c4Level = C4Level.L3_COMPONENT,
            kind = NodeKind.TS_CLIENT,
            contracts = listOf(
                ContractEndpoint("REST", "GET", "\${target.baseUrl}/files/search", "CONSUMER"),
                ContractEndpoint("REST", "GET", "\${WEBUI_BASE_URL}/ollama/api/version\${urlIdx ? `/\${urlIdx}` : ''}", "CONSUMER"),
                ContractEndpoint("REST", "GET", "\${WEBUI_BASE_URL}/api/v1/skills\${path}", "CONSUMER"),
                ContractEndpoint("REST", "GET", "\${WEBUI_BASE_URL}/analytics/users", "CONSUMER"),
                ContractEndpoint("REST", "POST", "\${WEBUI_BASE_URL}/api/v1/files/upload/dir", "CONSUMER"),
                ContractEndpoint("REST", "GET", "/api/v1/local/check", "CONSUMER", targetHost = "localhost")
            )
        )

        val result = PolyglotContractBridge.linkAndVerify(
            ArcGraph(
                projectName = "test",
                nodes = listOf(producer, pyConsumer, tsConsumer),
                edges = emptyList()
            )
        )

        val reportedPaths = result.violations.map { it.pathOrTopic }.toSet()
        assertEquals(
            setOf(
                "\${WEBUI_BASE_URL}/analytics/users",
                "\${WEBUI_BASE_URL}/api/v1/files/upload/dir",
                "/api/v1/local/check"
            ),
            reportedPaths
        )
        // Ensure weak single-leaf match (analytics/users vs folders/{id}/users) is NOT falsely paired
        val analyticsViolation = result.violations.single { it.pathOrTopic.endsWith("/analytics/users") }
        assertEquals(null, analyticsViolation.producerNodeId)
    }

    @Test
    fun `arbitrary APIRouter variable names work without polluting unrelated prefixes and stories and stress-tests are skipped`() {
        val tempDir = Files.createTempDirectory("arcdrift-prefect-khoj-dify").toFile()
        try {
            File(tempDir, "backend/microvm.py").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    HOOK_PATH_PREFIX = "/aws/lambda-microvms/runtime/v1/"
                    """.trimIndent()
                )
            }
            File(tempDir, "backend/routers/api_agents.py").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    from fastapi import APIRouter

                    api_agents = APIRouter()

                    @api_agents.get("")
                    async def list_agents():
                        return []

                    @api_agents.get("/{slug}")
                    async def get_agent(slug: str):
                        return {}
                    """.trimIndent()
                )
            }
            File(tempDir, "backend/main.py").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    from fastapi import FastAPI
                    from backend.routers import api_agents

                    app = FastAPI()
                    app.include_router(api_agents.api_agents, prefix="/api/agents")
                    """.trimIndent()
                )
            }
            File(tempDir, "web/agents.ts").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    export async function getAgent(slug: string) {
                        return fetch(`/api/agents/${'$'}{slug}`);
                    }
                    """.trimIndent()
                )
            }
            File(tempDir, "web/agents.stories.tsx").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    export const mock = () => http.post('/nonexistent/story/mock', () => null);
                    """.trimIndent()
                )
            }
            File(tempDir, "scripts/stress-test/setup.py").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    import requests
                    requests.post('/nonexistent/stress/endpoint')
                    """.trimIndent()
                )
            }

            val graph = PolyglotRepoScanner.scanRepository(tempDir)
            val result = PolyglotContractBridge.linkAndVerify(graph)
            assertTrue(result.violations.isEmpty(), "Expected no violations, got: ${result.violations}")

            val agentsRouter = requireNotNull(graph.nodeMap()["py.backend.routers.api_agents"])
            assertTrue(agentsRouter.contracts.any { it.pathOrTopic == "/api/agents/{slug}" })
            assertTrue(agentsRouter.contracts.none { it.pathOrTopic.contains("lambda-microvms") })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `linkAndVerify matches literal and parameterized REST segments bidirectionally without matching single-segment wildcards`() {
        val producer = ArcNode(
            id = "py.backend.api",
            label = "api.py",
            c4Level = C4Level.L3_COMPONENT,
            kind = NodeKind.REST_CONTROLLER,
            contracts = listOf(
                ContractEndpoint("REST", "GET", "/api/content/{content_source}", "PRODUCER"),
                ContractEndpoint("REST", "POST", "/api/model/chat", "PRODUCER"),
                ContractEndpoint("REST", "POST", "/api/model/voice", "PRODUCER"),
                ContractEndpoint("REST", "GET", "/health", "PRODUCER")
            )
        )
        val consumer = ArcNode(
            id = "ts.web.client",
            label = "client.ts",
            c4Level = C4Level.L3_COMPONENT,
            kind = NodeKind.TS_CLIENT,
            contracts = listOf(
                ContractEndpoint("REST", "GET", "/api/content/computer", "CONSUMER"),
                ContractEndpoint("REST", "POST", "/api/model/\${modelType}?id=", "CONSUMER"),
                ContractEndpoint("REST", "GET", "/\${unknownSingle}", "CONSUMER")
            )
        )
        val result = PolyglotContractBridge.linkAndVerify(
            ArcGraph(projectName = "test", nodes = listOf(producer, consumer), edges = emptyList())
        )
        assertEquals(listOf("/\${unknownSingle}"), result.violations.map { it.pathOrTopic })
        assertTrue(result.linkedEdges.isNotEmpty())
    }

    @Test
    fun `PythonAstParser extracts Flask-RESTX Namespace Resource classes and Flask Blueprint routes`() {
        val pySource = """
            from flask import Blueprint
            from flask_restx import Namespace, Resource

            console_ns = Namespace("console", path="/console/api")
            health_bp = Blueprint("health", __name__, url_prefix="/ops")

            @console_ns.route("/features/<uuid:tenant_id>")
            class FeatureApi(Resource):
                def get(self, tenant_id):
                    return {}

                def post(self, tenant_id):
                    return {}

            @health_bp.route("/ping", methods=["GET", "POST"])
            def ping():
                return "pong"
        """.trimIndent()

        val parsed = PythonAstParser.parsePythonFile(pySource)
        val keys = parsed.contracts.map { "${it.methodOrAction} ${it.pathOrTopic}" }.toSet()
        assertEquals(
            setOf(
                "GET /console/api/features/<uuid:tenant_id>",
                "POST /console/api/features/<uuid:tenant_id>",
                "GET /ops/ping",
                "POST /ops/ping"
            ),
            keys
        )
    }

    @Test
    fun `Flask register_blueprint and add_namespace mount prefixes cross-file uniformly with FastAPI include_router`() {
        val tempDir = Files.createTempDirectory("arcdrift-flask-mounts").toFile()
        try {
            File(tempDir, "api/users.py").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    from flask import Blueprint
                    users_bp = Blueprint("users", __name__)

                    @users_bp.route("/profile", methods=["GET"])
                    def profile():
                        return {}
                    """.trimIndent()
                )
            }
            File(tempDir, "api/billing.py").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    from flask_restx import Namespace, Resource
                    billing_ns = Namespace("billing")

                    @billing_ns.route("/invoices")
                    class InvoicesApi(Resource):
                        def get(self):
                            return []
                    """.trimIndent()
                )
            }
            File(tempDir, "api/app.py").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    from flask import Flask
                    from flask_restx import Api
                    from api import users, billing

                    app = Flask(__name__)
                    api = Api(app)
                    app.register_blueprint(users.users_bp, url_prefix="/api/v1/users")
                    api.add_namespace(billing.billing_ns, path="/api/v1/billing")
                    """.trimIndent()
                )
            }

            val graph = PolyglotRepoScanner.scanRepository(tempDir)
            val usersNode = requireNotNull(graph.nodeMap()["py.api.users"])
            assertEquals("/api/v1/users/profile", usersNode.contracts.single().pathOrTopic)

            val billingNode = requireNotNull(graph.nodeMap()["py.api.billing"])
            assertEquals("/api/v1/billing/invoices", billingNode.contracts.single().pathOrTopic)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `sameNamedSchema does not match wildcard dict or map types as route mismatch candidates`() {
        val producer = ArcNode(
            id = "py.backend.assistant",
            label = "api.py",
            c4Level = C4Level.L3_COMPONENT,
            kind = NodeKind.REST_CONTROLLER,
            contracts = listOf(
                ContractEndpoint(
                    protocol = "REST",
                    methodOrAction = "GET",
                    pathOrTopic = "/ajax-api/3.0/mlflow/assistant/providers/{provider}/health",
                    role = "PRODUCER",
                    responseDto = "dict[str, str]"
                )
            )
        )
        val consumer = ArcNode(
            id = "ts.web.switcher",
            label = "DevUserSwitcher.tsx",
            c4Level = C4Level.L3_COMPONENT,
            kind = NodeKind.TS_CLIENT,
            contracts = listOf(
                ContractEndpoint(
                    protocol = "REST",
                    methodOrAction = "GET",
                    pathOrTopic = "ajax-api/2.0/mlflow/users/current",
                    role = "CONSUMER",
                    responseDto = "UserInfoResponse"
                )
            )
        )

        val result = PolyglotContractBridge.linkAndVerify(
            ArcGraph(projectName = "test", nodes = listOf(producer, consumer), edges = emptyList())
        )
        assertEquals(1, result.violations.size)
        assertEquals(null, result.violations.single().producerNodeId)
    }

    @Test
    fun `import gating suppresses MSW http mocks in TS and non-HTTP client or session calls in Python`() {
        val tsMsw = """
            import { http, HttpResponse } from 'msw';
            export const handlers = [
                http.post('/api/v1/automations/filter', () => HttpResponse.json([]))
            ];
        """.trimIndent()
        assertTrue(TypeScriptAstParser.parseTypeScriptFile(tsMsw).contracts.isEmpty())

        val pyRedis = """
            import redis
            def get_cached(client, session):
                return client.get("/api/cache/key"), session.get("/api/session/key")
        """.trimIndent()
        assertTrue(PythonAstParser.parsePythonFile(pyRedis).contracts.isEmpty())
    }
}
