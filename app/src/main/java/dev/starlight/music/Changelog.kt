package dev.starlight.music

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

data class Release(val version: String, val date: String, val notes: List<String>)

/** Reads "## 1.2.3 (date)" headings and the "- " points under them. */
fun parseChangelog(text: String): List<Release> = text.split(Regex("(?m)^## ")).drop(1).map { part ->
    val head = part.lineSequence().first().trim()
    Release(head.substringBefore(' '), head.substringAfter('(', "").substringBefore(')'), notes(part))
}

private fun notes(text: String) = text.lines().filter { it.startsWith("- ") }.map { it.drop(2).trim() }

@Composable
internal fun ChangelogScreen(repo: Repo, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val releases = remember { parseChangelog(ctx.assets.open("CHANGELOG.md").use { it.readBytes().decodeToString() }) }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = Color.White) }
            Text("Changelog", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        }
        LazyColumn(contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // An update's own notes come with the release, as this app's copy can't know about it yet.
            repo.update?.let { u -> item { ReleaseCard(Release(u.version, "", notes(u.notes).ifEmpty { listOf("No notes for this release.") }), "Update available") } }
            items(releases, key = { it.version }) { ReleaseCard(it, "Installed".takeIf { _ -> it.version == repo.installedVersion }) }
        }
    }
}

@Composable
private fun ReleaseCard(r: Release, badge: String?) {
    Column(Modifier.fillMaxWidth().glass().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(r.version, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            if (badge != null) Text(badge, color = Lavender, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 10.dp))
            Spacer(Modifier.weight(1f))
            Text(r.date, color = Sub, fontSize = 12.sp)
        }
        r.notes.forEach { n ->
            Row { Text("•", color = Lavender, modifier = Modifier.width(16.dp)); Text(n, color = Color.White.copy(alpha = 0.85f), fontSize = 14.sp) }
        }
    }
}
