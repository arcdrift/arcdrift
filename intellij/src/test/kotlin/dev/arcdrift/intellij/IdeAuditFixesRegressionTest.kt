package dev.arcdrift.intellij

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.arcdrift.core.model.ArcGraph
import dev.arcdrift.intellij.service.ArcDriftProjectService
import dev.arcdrift.intellij.ui.JcefCanvasPanel
import org.junit.Assert

class IdeAuditFixesRegressionTest : BasePlatformTestCase() {

    fun `test JcefCanvasPanel validates trusted canvas URLs and agent base URLs`() {
        val panel = JcefCanvasPanel(project, testRootDisposable, enableJcefBrowser = false)
        Assert.assertTrue(panel.isTrustedCanvasUrl("http://arcdrift.local/index.html"))
        Assert.assertTrue(panel.isTrustedCanvasUrl("about:blank"))
        Assert.assertFalse(panel.isTrustedCanvasUrl("https://evil.example.com/phish.html"))
        Assert.assertFalse(panel.isTrustedCanvasUrl("javascript:alert(1)"))

        Assert.assertTrue(panel.isValidAgentBaseUrl("https://api.openai.com/v1"))
        Assert.assertTrue(panel.isValidAgentBaseUrl("http://127.0.0.1:1234/v1"))
        Assert.assertFalse(panel.isValidAgentBaseUrl("file:///etc/passwd"))
        Assert.assertFalse(panel.isValidAgentBaseUrl("https://user:pass@api.openai.com/v1"))
    }

    fun `test ArcDriftProjectService updateGraph updates currentGraph and notifies listeners`() {
        val service = ArcDriftProjectService.getInstance(project)
        var notifiedName: String? = null
        service.addGraphListener(testRootDisposable) { g ->
            notifiedName = g.projectName
        }
        val customGraph = ArcGraph(projectName = "updated-via-service")
        service.updateGraph(customGraph)
        Assert.assertEquals("updated-via-service", service.currentGraph.projectName)
        Assert.assertEquals("updated-via-service", notifiedName)
    }
}
