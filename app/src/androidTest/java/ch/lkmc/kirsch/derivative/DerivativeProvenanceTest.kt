package ch.lkmc.kirsch.derivative

import android.test.InstrumentationTestCase
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.imgcodecs.Imgcodecs

@Suppress("DEPRECATION")
class DerivativeProvenanceTest : InstrumentationTestCase() {
    override fun setUp() {
        super.setUp()
        check(OpenCVLoader.initLocal())
    }

    fun testRestorationRotationGraphKeepsMediaTypesAndRestorationChain() {
        val root = File(instrumentation.targetContext.cacheDir, "derivative-provenance-${UUID.randomUUID()}")
        check(root.mkdirs())
        val source = Mat(64, 96, CvType.CV_8UC3, Scalar(40.0, 100.0, 170.0))
        try {
            val master = File(root, "derivatives/acquisition-master.jpg")
            check(master.parentFile?.mkdirs() == true)
            check(Imgcodecs.imwrite(master.absolutePath, source))
            val manifest = File(root, "scan.json").apply {
                writeText(
                    JSONObject()
                        .put("scan_id", "test-provenance")
                        .put("state", "review")
                        .put("working_image_path", "derivatives/acquisition-master.jpg")
                        .put("preview_path", "derivatives/acquisition-master.jpg")
                        .put("derivatives", JSONArray(listOf(
                            JSONObject()
                                .put("path", "derivatives/acquisition-master.jpg")
                                .put("kind", "acquisition-master")
                                .put("media_type", "image/jpeg"),
                        )))
                        .toString(),
                )
            }
            DerivativeStore.createRestoration(manifest, RestorationRecipe.DESCREEN)
            DerivativeStore.createRotation(manifest)
            val record = JSONObject(manifest.readText())
            val preview = record.getString("preview_path")
            val derivatives = record.getJSONArray("derivatives")
            val nodes = (0 until derivatives.length()).map { index ->
                val entry = derivatives.getJSONObject(index)
                assertEquals("Every derivative records a media type", false, entry.optString("media_type").isBlank())
                if (entry.getString("path").endsWith(".tif")) {
                    assertEquals("image/tiff", entry.getString("media_type"))
                }
                DerivativeNode(
                    entry.getString("path"),
                    entry.getString("kind"),
                    entry.optString("recipe"),
                    entry.optString("parent_path").takeIf(String::isNotBlank),
                )
            }
            assertEquals(
                listOf("descreen", "rotate-clockwise"),
                DerivativeChain.restorationRecipes(nodes, preview),
            )
        } finally {
            source.release()
            root.deleteRecursively()
        }
    }
}
