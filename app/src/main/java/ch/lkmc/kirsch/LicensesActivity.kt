package ch.lkmc.kirsch

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.Html
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.ScrollView
import org.json.JSONObject

/**
 * Lists every component in the generated AboutLibraries definitions
 * (res/raw/aboutlibraries.json) and every notice file under assets/licenses/, and shows
 * each one's full license and NOTICE texts. Framework classes only: works without AndroidX
 * or Compose and adds no dependency (and so no notice) of its own.
 */
class LicensesActivity : Activity() {
    private class Entry(val title: String, val subtitle: String, val load: () -> CharSequence) {
        override fun toString() = if (subtitle.isEmpty()) title else "$title\n$subtitle"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTitle(R.string.open_source_licenses)
        SystemBars.optIn(this)
        val entries = (libraryEntries() + assetEntries()).sortedBy { it.title.lowercase() }
        val list = ListView(this).apply {
            divider = null
            addHeaderView(readingWidth(topBar(R.string.open_source_licenses) { finish() }), null, false)
            adapter = object : ArrayAdapter<Entry>(context, 0, entries) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val entry = entries[position]
                    return readingWidth(option(entry.title, entry.subtitle).apply {
                        setPadding(dp(24), dp(14), dp(24), dp(14))
                    })
                }
            }
            onItemClickListener = AdapterView.OnItemClickListener { parent, _, position, _ ->
                show(parent.getItemAtPosition(position) as Entry, dp(20))
            }
        }
        SystemBars.pad(list, left = true, top = true, right = true, bottom = true)
        setContentView(list)
    }

    private fun libraryEntries(): List<Entry> {
        val json = resources.openRawResource(R.raw.aboutlibraries).bufferedReader().use { it.readText() }
        val root = JSONObject(json)
        val licenses = root.getJSONObject("licenses")
        val libraries = root.getJSONArray("libraries")
        return (0 until libraries.length()).map { index ->
            val lib = libraries.getJSONObject(index)
            val keys = lib.optJSONArray("licenses")
            val texts = (0 until (keys?.length() ?: 0)).mapNotNull { licenses.optJSONObject(keys!!.getString(it)) }
            val name = lib.optString("name").ifBlank { lib.getString("uniqueId") }
            Entry(
                title = listOf(name, lib.optString("artifactVersion")).filter { it.isNotBlank() }.joinToString(" "),
                subtitle = texts.map { it.optString("spdxId").ifBlank { it.optString("name") } }.distinct().joinToString(", "),
            ) {
                buildString {
                    // Creators first: CC BY attribution names them (android recipe).
                    val developers = lib.optJSONArray("developers")
                    val creators = (0 until (developers?.length() ?: 0))
                        .mapNotNull { developers!!.optJSONObject(it)?.optString("name")?.takeIf { name -> name.isNotBlank() } }
                        .ifEmpty { listOfNotNull(lib.optJSONObject("organization")?.optString("name")?.takeIf { it.isNotBlank() }) }
                    if (creators.isNotEmpty()) append(creators.joinToString(", ")).append("\n\n")
                    for (field in listOf("website", "description")) {
                        lib.optString(field).takeIf { it.isNotBlank() }?.let { append(it).append("\n\n") }
                    }
                    for (text in texts) {
                        append(text.optString("name")).append("\n\n").append(text.optString("content").trim()).append("\n\n")
                    }
                }
            }
        }
    }

    /** Notices that are not library definitions, e.g. Rust-Licenses.html or a native notices file. */
    private fun assetEntries(): List<Entry> =
        assets.list("licenses").orEmpty().sorted()
            .filter { assets.list("licenses/$it").isNullOrEmpty() } // files only, not folders
            .map { file ->
                Entry(file, "") {
                    val text = assets.open("licenses/$file").bufferedReader().use { it.readText() }
                    if (file.endsWith(".html")) Html.fromHtml(text, Html.FROM_HTML_MODE_LEGACY) else text
                }
            }

    private fun show(entry: Entry, pad: Int) {
        val body = label(Type.BODY).apply {
            text = entry.load()
            setTextIsSelectable(true)
            setPadding(pad, pad, pad, pad)
        }
        AlertDialog.Builder(this)
            .setTitle(entry.title)
            .setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }
}
