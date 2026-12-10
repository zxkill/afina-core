package dev.afina.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.ClickableText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp

/**
 * Small Compose Markdown renderer for chat answers. It covers headings, lists,
 * fenced code, bold/italic, inline code and HTTP(S) links without adding a
 * heavyweight Markdown dependency. The source text is never mutated.
 */
@Composable
fun MarkdownText(text: String, color: Color, modifier: Modifier = Modifier) {
    val blocks = remember(text) { parseBlocks(text) }
    Column(modifier.fillMaxWidth()) {
        for (block in blocks) {
            when (block) {
                is MdBlock.Heading -> Text(
                    inline(block.text), color = color,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.fillMaxWidth(),
                )
                is MdBlock.Bullet -> Row(Modifier.fillMaxWidth()) {
                    Text("• ", color = color)
                    InlineMarkdown(block.text, color, Modifier.weight(1f))
                }
                is MdBlock.Code -> Text(
                    block.text, color = color, fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.18f))
                        .padding(8.dp),
                )
                is MdBlock.Paragraph -> InlineMarkdown(block.text, color, Modifier.fillMaxWidth())
            }
        }
    }
}

private sealed interface MdBlock {
    data class Paragraph(val text: String) : MdBlock
    data class Heading(val text: String) : MdBlock
    data class Bullet(val text: String) : MdBlock
    data class Code(val text: String) : MdBlock
}

private fun parseBlocks(raw: String): List<MdBlock> {
    val out = mutableListOf<MdBlock>()
    val lines = raw.replace("\r\n", "\n").split('\n')
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        if (line.trimStart().startsWith("```")) {
            val code = StringBuilder()
            i++
            while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                if (code.isNotEmpty()) code.append('\n')
                code.append(lines[i])
                i++
            }
            i++
            out += MdBlock.Code(code.toString())
            continue
        }
        when {
            line.isBlank() -> out += MdBlock.Paragraph("")
            line.startsWith("#") -> out += MdBlock.Heading(line.trimStart('#', ' '))
            line.trimStart().startsWith("- ") || line.trimStart().startsWith("* ") ->
                out += MdBlock.Bullet(line.trimStart().removePrefix("- ").removePrefix("* "))
            Regex("^\\s*\\d+[.)]\\s+.*").containsMatchIn(line) ->
                out += MdBlock.Bullet(line.trimStart().replaceFirst(Regex("^\\d+[.)]\\s+"), ""))
            else -> out += MdBlock.Paragraph(line)
        }
        i++
    }
    return out
}

@Composable
private fun InlineMarkdown(text: String, color: Color, modifier: Modifier = Modifier) {
    val uri = LocalUriHandler.current
    val annotated = remember(text, color) { inline(text) }
    ClickableText(
        text = annotated,
        style = MaterialTheme.typography.bodyMedium.copy(color = color),
        modifier = modifier,
        onClick = { offset ->
            annotated.getStringAnnotations("URL", offset, offset).firstOrNull()?.let {
                runCatching { uri.openUri(it.item) }
            }
        },
    )
}

private val inlinePattern = Regex(
    "(\\*\\*[^*\\n]+\\*\\*|\\*[^*\\n]+\\*|`[^`\\n]+`|\\[[^]\\n]+]\\([^)\\n]+\\)|https?://[^\\s)]+)"
)

private fun inline(text: String): AnnotatedString = buildAnnotatedString {
    var pos = 0
    for (m in inlinePattern.findAll(text)) {
        if (m.range.first > pos) append(text.substring(pos, m.range.first))
        val token = m.value
        val start = length
        when {
            token.startsWith("**") && token.endsWith("**") -> {
                append(token.removeSurrounding("**"))
                addStyle(SpanStyle(fontWeight = FontWeight.Bold), start, length)
            }
            token.startsWith("*") && token.endsWith("*") -> {
                append(token.removeSurrounding("*"))
                addStyle(SpanStyle(fontStyle = androidx.compose.ui.text.font.FontStyle.Italic), start, length)
            }
            token.startsWith("`") && token.endsWith("`") -> {
                append(token.removeSurrounding("`"))
                addStyle(SpanStyle(fontFamily = FontFamily.Monospace), start, length)
            }
            token.startsWith("[") -> {
                val label = token.substringAfter('[').substringBefore(']')
                val url = token.substringAfter("](").substringBefore(')')
                append(label)
                addStyle(SpanStyle(color = MaterialThemeColorLink, textDecoration = TextDecoration.Underline), start, length)
                addStringAnnotation("URL", url, start, length)
            }
            else -> {
                append(token)
                addStyle(SpanStyle(textDecoration = TextDecoration.Underline), start, length)
                addStringAnnotation("URL", token.trimEnd('.', ',', ';', ')'), start, length)
            }
        }
        pos = m.range.last + 1
    }
    if (pos < text.length) append(text.substring(pos))
}

// Compose's link color is not accessible from a non-composable parser. A stable
// blue works on both server themes; the underline communicates clickability.
private val MaterialThemeColorLink = Color(0xFF64B5F6)
