package app.commonplace.ui

import android.content.ClipData
import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.fadeOut
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.expandVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Calculate
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.clickable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.commonplace.CommonplaceApp
import kotlinx.coroutines.launch
import uniffi.commonplace_ffi.AnswerCard
import uniffi.commonplace_ffi.AnswerSegment
import uniffi.commonplace_ffi.AskStage
import uniffi.commonplace_ffi.SourceItem
import uniffi.commonplace_ffi.TurnKind
import java.util.Locale
import kotlinx.coroutines.delay

/** A source the user wants to read: the passage plus the sentence to highlight. */
data class OpenSource(val source: SourceItem, val highlight: String)

@Composable
fun TurnView(
    turn: Turn,
    showTimings: Boolean,
    onOpen: (OpenSource) -> Unit,
    onThinkThrough: (() -> Unit)?,
    onRetry: (() -> Unit)?,
    onAsk: ((String) -> Unit)?,
    onDraft: ((String) -> Unit)?,
    speaking: Boolean,
    speakError: String?,
    onSpeak: () -> Unit,
    /** Opens the packs to get; null when the catalog has none left for this phone. */
    onMorePacks: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    // A citation count is a deterministic fact: a finished answer with none did not use the library.
    val citesNone = turn.done && turn.error == null && !turn.stopped && !turn.searchOnly && turn.kind == TurnKind.QUESTION &&
        turn.hasAnswer && turn.cited.isEmpty()
    // Streamed text grows line by line. An animated size would clip each new line and trail behind it.
    val streaming = turn.answering && turn.hasAnswer
    Column(modifier.fillMaxWidth().then(if (streaming) Modifier else Modifier.animateContentSize()).testTag("turn")) {
        Row(verticalAlignment = Alignment.Top) {
            if (turn.think) {
                Icon(Icons.Outlined.Psychology, "Asked with Think", tint = MaterialTheme.colorScheme.secondary, modifier = Modifier.padding(top = 6.dp, end = 8.dp).size(22.dp))
            }
            Text(turn.query, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.testTag("turn_query"))
        }
        Spacer(Modifier.height(10.dp))
        StageLine(turn, showTimings)
        if (turn.loadingModel) ModelLoadRule(Modifier.padding(top = 12.dp))
        Spacer(Modifier.height(14.dp))

        val card = turn.card
        AnimatedVisibility(visible = card != null, enter = fadeIn() + expandVertically()) {
            // The card is what there is to read during the wait; the first word of an answer folds it away.
            if (card != null) EvidenceCard(card, onOpen, foldable = !turn.searchOnly && turn.hasAnswer && turn.error == null, closest = citesNone, sweepKey = if (turn.restored) null else "card-${turn.id}")
        }

        val err = turn.error
        if (err != null) {
            Spacer(Modifier.height(14.dp))
            ErrorNote(err)
            if (onRetry != null) RetryButton(onRetry)
        } else if (turn.searchOnly && turn.done) {
            Spacer(Modifier.height(14.dp))
            val why = turn.modelError?.let { "The model could not load ($it)" } ?: "No language model is installed"
            InfoNote("$why, so this shows search results only. Add a model pack in Library for written answers.")
        } else if (!turn.searchOnly && card != null) {
            Spacer(Modifier.height(18.dp))
            if (turn.think && turn.hasThought) {
                ThoughtBlock(turn)
                Spacer(Modifier.height(14.dp))
            }
            // The rule runs while the model reads; it fills up and fades as the first word arrives.
            val reading = !turn.hasAnswer && turn.answering && !turn.hasThought
            AnimatedVisibility(
                visible = reading,
                enter = fadeIn(tween(200)),
                exit = fadeOut(tween(260, delayMillis = 160)) + shrinkVertically(tween(260, delayMillis = 160)),
            ) {
                ReadingRule(finishing = transition.targetState == EnterExitState.PostExit)
            }
            if (turn.hasAnswer || !turn.answering) {
                AnswerText(turn, onOpen, Modifier.riseIn("answer-${turn.id}", rise = 8.dp, enabled = !turn.restored))
            }
            if (turn.doubted) {
                Spacer(Modifier.height(10.dp))
                UnverifiedLegend()
            }
            AnimatedVisibility(citesNone, enter = expandVertically() + fadeIn()) {
                NoCitationNote(onMorePacks)
            }
        }

        // A finished answer shows the sources it cites first, in the order it cites them. The numbers stay.
        val cited = if (turn.done) turn.cited else emptyList()
        val sources = turn.sources.ifEmpty { card?.sources ?: emptyList() }
            .sortedBy { s -> cited.indexOf(s.n).takeIf { turn.sources.isNotEmpty() && it >= 0 } ?: Int.MAX_VALUE }
        // While the words stream, the row stays away: under the growing text it would slide down with each line.
        val showSources = sources.isNotEmpty() && (turn.done || (turn.sources.isNotEmpty() && !turn.hasAnswer))
        AnimatedVisibility(showSources, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            Column {
                Spacer(Modifier.height(18.dp))
                SectionLabel("Sources", Modifier.padding(bottom = 8.dp))
                SourcesRow(sources, numbered = turn.sources.isNotEmpty(), onOpen = onOpen, key = turn.id, animate = !turn.restored)
            }
        }

        if (turn.done && turn.error == null && !turn.searchOnly && turn.kind != TurnKind.CHAT) {
            Spacer(Modifier.height(8.dp))
            Column(Modifier.riseIn("actions-${turn.id}", delayMs = 120, rise = 10.dp, enabled = !turn.restored)) {
                AnswerActions(turn, onRetry, speaking, onSpeak)
                if (speakError != null) {
                    Text(
                        "Could not read the answer aloud: $speakError",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(bottom = 6.dp).testTag("speak_error"),
                    )
                }
                val think = onThinkThrough.takeIf { !turn.think && !turn.stopped && turn.kind == TurnKind.QUESTION }
                val ask = onAsk.takeIf { !turn.stopped }
                if (think != null || ask != null) FollowUpChips(turn, think, ask, onDraft)
            }
        }
    }
}

/** What the stage line shows: work in progress, stopped, or done. */
private enum class StageMark { Working, Stopped, Done, Doubted, None }

@Composable
private fun StageLine(turn: Turn, showTimings: Boolean) {
    val c = MaterialTheme.colorScheme
    val (mark, text) = when {
        turn.answering -> StageMark.Working to stageText(turn)
        turn.stopped -> StageMark.Stopped to "Stopped"
        turn.error == null && turn.kind != TurnKind.CHAT -> {
            val read = turn.sources.size.takeIf { it > 0 } ?: turn.card?.sources?.size ?: 0
            val cited = turn.cited.size
            val n = maxOf(read, cited)
            val doubted = turn.doubted
            val t = turn.timing
            (if (doubted) StageMark.Doubted else StageMark.Done) to buildString {
                append(
                    when {
                        turn.searchOnly -> if (n == 1) "Found 1 passage" else "Found $n passages"
                        cited > 0 -> "Cites $cited of $n ${if (n == 1) "source" else "sources"}"
                        turn.kind == TurnKind.REFORMAT -> "Rewritten"
                        n > 0 -> "Read $n ${if (n == 1) "source" else "sources"}, cites none"
                        else -> "Answered"
                    },
                )
                if (doubted) append(" · some sentences unverified")
                turn.thinkMs?.let { append(" · thought for ${it / 1000} s") }
                if (t != null) append(" · ${seconds(t.totalMs)}")
            }
        }
        else -> StageMark.None to ""
    }
    val reduce = rememberReduceMotion()
    AnimatedContent(
        targetState = mark to text,
        transitionSpec = {
            if (reduce) fadeIn(tween(0)) togetherWith fadeOut(tween(0))
            else (fadeIn(tween(220, delayMillis = 60)) + slideInVertically(tween(260)) { it / 2 }) togetherWith
                (fadeOut(tween(120)) + slideOutVertically(tween(180)) { -it / 2 })
        },
        label = "stage",
        modifier = Modifier.testTag("stage_line"),
    ) { (m, label) ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            when (m) {
                StageMark.Working -> {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(label, style = MaterialTheme.typography.labelLarge, color = c.primary)
                }
                StageMark.Stopped -> {
                    Icon(Icons.Outlined.StopCircle, null, tint = c.outline, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(label, style = MaterialTheme.typography.labelLarge, color = c.onSurfaceVariant)
                }
                // Neutral on purpose: the line counts sources, and a citation can still point to a wrong article.
                StageMark.Done -> {
                    Icon(Icons.AutoMirrored.Outlined.MenuBook, null, tint = c.outline, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(label, style = MaterialTheme.typography.labelLarge, color = c.onSurfaceVariant)
                }
                StageMark.Doubted -> {
                    Icon(Icons.Outlined.Info, null, tint = LocalExtra.current.unverified, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(label, style = MaterialTheme.typography.labelLarge, color = LocalExtra.current.unverified)
                }
                StageMark.None -> {}
            }
        }
    }
    val t = turn.timing
    if (showTimings && t != null) {
        Spacer(Modifier.height(4.dp))
        val parts = buildList {
            add("card ${seconds(t.cardMs)}")
            t.ttftMs?.let { add("first word ${seconds(it)}") }
            // A stop after a token or two leaves a meaningless rate.
            if (!turn.stopped) t.decodeTps?.let { add(String.format(Locale.ROOT, "%.1f tok/s", it)) }
            if (t.cachedTokens > 0u) add("prefix cached")
        }
        Text(parts.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = c.outline, modifier = Modifier.testTag("timings"))
    }
}

private fun stageText(turn: Turn): String = if (turn.loadingModel) {
    "Loading the model…"
} else when (turn.stage) {
    AskStage.SEARCHING -> "Searching your library…"
    AskStage.READING -> "Reading ${turn.stageDetail} sources…"
    AskStage.COMPUTING -> "Working out the numbers…"
    // Thinking starts once the model has read the sources.
    AskStage.THINKING -> if (!turn.hasThought) readingText(turn) else "Thinking it through…"
    // Reformat and small-talk turns read no evidence; their card is empty.
    AskStage.WRITING -> when {
        turn.hasAnswer || turn.card?.top == null -> "Writing…"
        turn.hasThought -> if (turn.thoughtDone) "Writing…" else "Thinking it through…"
        else -> readingText(turn)
    }
    AskStage.DONE -> "Finishing…"
}

private fun readingText(turn: Turn): String {
    val n = turn.sources.size.takeIf { it > 0 } ?: turn.card?.sources?.size ?: 0
    return if (n > 1) "Reading $n sources…" else "Reading the source…"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EvidenceCard(card: AnswerCard, onOpen: (OpenSource) -> Unit, foldable: Boolean, closest: Boolean, sweepKey: Any?) {
    val top = card.top ?: return
    val c = MaterialTheme.colorScheme
    var unfolded by rememberSaveable { mutableStateOf(false) }
    val open = !foldable || unfolded
    val turnUp by animateFloatAsState(if (open) 180f else 0f, tween(220), label = "card_chevron")
    // The answer did not use this passage, so nothing in it counts as the cited sentence or as a short answer.
    val mark = if (closest) "" else card.highlight
    Surface(
        onClick = { if (open) onOpen(OpenSource(top, mark)) else unfolded = true },
        shape = MaterialTheme.shapes.medium,
        color = c.surfaceContainerLow,
        border = BorderStroke(1.dp, c.outlineVariant),
        modifier = Modifier.fillMaxWidth().testTag("evidence_card"),
    ) {
        Column(Modifier.padding(start = 14.dp, end = if (foldable) 4.dp else 14.dp, top = if (foldable) 4.dp else 12.dp, bottom = if (open || card.featured != null || card.computed.isNotEmpty()) 12.dp else 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.AutoMirrored.Outlined.MenuBook, null, tint = c.primary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(top.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val sub = listOf(top.section, top.packTitle, top.license).filter { it.isNotBlank() }.joinToString(" · ")
                    Text(sub, style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (closest) {
                    Text("Closest match", style = MaterialTheme.typography.labelSmall, color = c.secondary, modifier = Modifier.padding(start = 8.dp).testTag("closest_match"))
                } else if (card.fromCards) {
                    Text("Key facts", style = MaterialTheme.typography.labelSmall, color = c.secondary)
                }
                if (foldable) {
                    IconButton(onClick = { unfolded = !unfolded }, modifier = Modifier.testTag("evidence_fold")) {
                        Icon(
                            Icons.Outlined.KeyboardArrowDown,
                            if (open) "Hide the excerpt" else "Show the excerpt",
                            tint = c.onSurfaceVariant,
                            modifier = Modifier.size(20.dp).rotate(turnUp),
                        )
                    }
                }
            }
            val inner = Modifier.padding(end = if (foldable) 10.dp else 0.dp)
            card.featured?.takeIf { !closest }?.let { f ->
                // The reader's short answer; it can be wrong, so its source is always named.
                Spacer(Modifier.height(8.dp))
                Text(f.text, style = MaterialTheme.typography.titleLarge, color = c.primary, modifier = inner.testTag("featured"))
                Text("Quick answer from ${f.source.title}", style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant, modifier = inner)
            }
            AnimatedVisibility(open, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                Column(inner) {
                    Spacer(Modifier.height(8.dp))
                    val body = remember(card) { excerpt(card.topText, card.highlight, max = 280, lead = 40) }
                    MarkedText(
                        body,
                        mark,
                        ReadingStyle.copy(fontSize = 15.sp, lineHeight = 23.sp),
                        sweepKey = sweepKey,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (card.facts.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        FactTable(card)
                    }
                }
            }
            if (card.computed.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (x in card.computed) {
                        AssistChip(
                            onClick = {},
                            label = { Text(x) },
                            leadingIcon = { Icon(Icons.Outlined.Calculate, null, Modifier.size(AssistChipDefaults.IconSize)) },
                        )
                    }
                }
            }
        }
    }
}

/** Wikidata facts as label/value rows: the first three, the rest behind "Show more". */
@Composable
private fun FactTable(card: AnswerCard) {
    val names = card.facts.map { it.entity }.distinct()
    if (names.size >= 2) {
        CompareTable(card, names)
        return
    }
    val c = MaterialTheme.colorScheme
    var expanded by remember(card) { mutableStateOf(false) }
    val shown = if (expanded) card.facts else card.facts.take(3)
    Column(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).background(c.surfaceContainerHigh).padding(horizontal = 10.dp, vertical = 6.dp)
            .testTag("fact_table"),
    ) {
        for (f in shown) {
            Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.Top) {
                val label = if (card.entities.size > 1) "${f.entity} · ${f.label}" else f.label
                Text(label, style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant, modifier = Modifier.weight(0.42f).padding(top = 1.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    f.value + (f.`when`?.let { " ($it)" } ?: ""),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(0.58f),
                )
            }
        }
        if (card.facts.size > 3) {
            Text(
                if (expanded) "Show less" else "Show ${card.facts.size - 3} more",
                style = MaterialTheme.typography.labelMedium,
                color = c.primary,
                modifier = Modifier.clickable { expanded = !expanded }.padding(vertical = 6.dp),
            )
        }
        Text("Wikidata", style = MaterialTheme.typography.labelSmall, color = c.outline)
    }
}

/** Facts of several entities side by side: one row per property, one column per entity. */
@Composable
private fun CompareTable(card: AnswerCard, names: List<String>) {
    val c = MaterialTheme.colorScheme
    val labels = card.facts.map { it.label }.distinct()
    var expanded by remember(card) { mutableStateOf(false) }
    val cell = Modifier.padding(start = 8.dp)
    Column(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).background(c.surfaceContainerHigh).padding(horizontal = 10.dp, vertical = 6.dp)
            .testTag("fact_table"),
    ) {
        Row(Modifier.padding(vertical = 3.dp)) {
            Spacer(Modifier.weight(0.3f))
            for (n in names) {
                Text(n, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, modifier = cell.weight(0.7f / names.size))
            }
        }
        for (l in if (expanded) labels else labels.take(4)) {
            Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.Top) {
                Text(l, style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant, modifier = Modifier.weight(0.3f).padding(top = 1.dp))
                for (n in names) {
                    val f = card.facts.firstOrNull { it.entity == n && it.label == l }
                    Text(
                        f?.let { it.value + (it.`when`?.let { w -> " ($w)" } ?: "") } ?: "—",
                        // Narrow columns: hyphenate a long name instead of breaking it at the edge.
                        style = MaterialTheme.typography.bodyMedium.copy(hyphens = Hyphens.Auto, lineBreak = LineBreak.Paragraph),
                        fontWeight = FontWeight.Medium,
                        modifier = cell.weight(0.7f / names.size),
                    )
                }
            }
        }
        if (labels.size > 4) {
            Text(
                if (expanded) "Show less" else "Show ${labels.size - 4} more",
                style = MaterialTheme.typography.labelMedium,
                color = c.primary,
                modifier = Modifier.clickable { expanded = !expanded }.padding(vertical = 6.dp),
            )
        }
        Text("Wikidata", style = MaterialTheme.typography.labelSmall, color = c.outline)
    }
}

@Composable
private fun AnswerText(turn: Turn, onOpen: (OpenSource) -> Unit, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    val colors = AnswerColors(cite = c.primary, unverified = LocalExtra.current.unverified, codeBackground = c.surfaceContainerHigh)
    val open by rememberUpdatedState(onOpen)
    val onCite: (UInt, String) -> Unit = remember(turn) { { n, sentence -> turn.source(n)?.let { open(OpenSource(it, sentence)) } } }
    val shown by rememberReveal(turn, live = turn.answering) { revealLength(turn.segments) }
    val blocks = remember(turn.segments, shown, turn.answering, colors) {
        val whole = shown >= revealLength(turn.segments)
        answerBlocks(if (whole) turn.segments else turn.segments.revealed(shown), colors, cursor = turn.answering || !whole, onCite)
    }
    val body = MaterialTheme.typography.bodyLarge
    SelectionContainer {
        Column(modifier.fillMaxWidth().testTag("answer_text")) {
            blocks.forEachIndexed { i, b ->
                if (i > 0) Spacer(Modifier.height(if (b.gapBefore) 14.dp else if (b.kind == AnswerBlock.Kind.Item) 4.dp else 8.dp))
                when (b.kind) {
                    AnswerBlock.Kind.Heading -> Text(b.text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
                    AnswerBlock.Kind.Paragraph -> Text(b.text, style = body)
                    AnswerBlock.Kind.Item -> Row(Modifier.padding(start = (b.level * 18).dp)) {
                        Text(b.marker, style = body, color = c.primary, fontWeight = FontWeight.SemiBold, modifier = Modifier.widthIn(min = 22.dp).padding(end = 6.dp))
                        Text(b.text, style = body)
                    }
                }
            }
        }
    }
}

/**
 * A rule that draws across the page while the model reads the evidence. It is paced by how long reading took on
 * this phone before (`Prefs.readMs`): it reaches 90% at that time, then creeps on until the first word replaces it.
 */
@Composable
private fun ReadingRule(finishing: Boolean) {
    val expected = (LocalContext.current.applicationContext as CommonplaceApp).engine.prefs.readMs
    val p = remember { Animatable(0f) }
    LaunchedEffect(finishing) {
        if (finishing) {
            p.animateTo(1f, tween(160))
        } else {
            p.animateTo(0.9f, tween(expected, easing = LinearOutSlowInEasing))
            p.animateTo(0.97f, tween(expected * 2, easing = LinearEasing))
        }
    }
    InkRule({ p.value }, Modifier.padding(vertical = 6.dp).testTag("reading_rule"))
}

@Composable
private fun NoCitationNote(onMorePacks: (() -> Unit)?) {
    Column(Modifier.padding(top = 14.dp).testTag("no_citation_note")) {
        InfoNote("This answer cites nothing from your library, so check it elsewhere." + if (onMorePacks != null) " More packs can help." else "")
        if (onMorePacks != null) {
            TextButton(onClick = onMorePacks, modifier = Modifier.testTag("more_packs")) { Text("See more packs") }
        }
    }
}

@Composable
private fun UnverifiedLegend() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.Info, null, tint = LocalExtra.current.unverified, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            "The sources do not support the underlined sentences. Check them.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun SourcesRow(sources: List<SourceItem>, numbered: Boolean, onOpen: (OpenSource) -> Unit, key: Any = Unit, animate: Boolean = false) {
    val c = MaterialTheme.colorScheme
    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(end = 16.dp), modifier = Modifier.testTag("sources_row")) {
        itemsIndexed(sources) { i, s ->
            Surface(
                onClick = { onOpen(OpenSource(s, "")) },
                shape = MaterialTheme.shapes.medium,
                color = c.surfaceContainerLowest,
                border = hairline(),
                modifier = Modifier.width(232.dp).height(108.dp).riseIn("source-$key-$i", delayMs = minOf(i, 4) * 70, rise = 12.dp, enabled = animate),
            ) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        NumberDisc(if (numbered) s.n else (i + 1).toUInt())
                        Spacer(Modifier.width(8.dp))
                        Text(s.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (s.section.isNotBlank()) {
                        Text(s.section, style = MaterialTheme.typography.labelSmall, color = c.primary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                    }
                    // The license is in the reader, one tap away; the card names only the pack.
                    Text(s.packTitle, style = MaterialTheme.typography.labelSmall, color = c.outline, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp).testTag("source_credit_line"))
                    Spacer(Modifier.height(4.dp))
                    Text(s.snippet, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = if (s.section.isBlank()) 2 else 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun AnswerActions(turn: Turn, onRetry: (() -> Unit)?, speaking: Boolean, onSpeak: () -> Unit) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    // The offset lines the first icon up with the answer text; an IconButton pads its 24 dp icon to 48 dp.
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.offset(x = (-12).dp)) {
        IconButton(
            onClick = { scope.launch { clipboard.setClipEntry(ClipData.newPlainText("Answer", shareText(turn, withQuestion = false)).toClipEntry()) } },
            modifier = Modifier.testTag("copy_answer"),
        ) {
            Icon(Icons.Outlined.ContentCopy, "Copy answer", Modifier.size(20.dp), tint = tint)
        }
        IconButton(
            onClick = {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, shareText(turn, withQuestion = true))
                context.startActivity(Intent.createChooser(send, null))
            },
            modifier = Modifier.testTag("share_answer"),
        ) { Icon(Icons.Outlined.Share, "Share answer", Modifier.size(20.dp), tint = tint) }
        IconButton(onClick = onSpeak, modifier = Modifier.testTag("read_aloud")) {
            if (speaking) Icon(Icons.Outlined.Stop, "Stop reading", Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
            else Icon(Icons.AutoMirrored.Outlined.VolumeUp, "Read aloud", Modifier.size(22.dp), tint = tint)
        }
        if (onRetry != null) {
            IconButton(onClick = onRetry, modifier = Modifier.testTag("retry")) { Icon(Icons.Outlined.Refresh, "Retry", Modifier.size(22.dp), tint = tint) }
        }
    }
}

/** Next steps under an answer: think it through, and under the latest one rewrite it, compare its main topic, or go on to a related article. */
@Composable
private fun FollowUpChips(turn: Turn, onThinkThrough: (() -> Unit)?, onAsk: ((String) -> Unit)?, onDraft: ((String) -> Unit)?) {
    Row(Modifier.horizontalScroll(rememberScrollState()).testTag("follow_up_chips"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (onThinkThrough != null) {
            AssistChip(
                onClick = onThinkThrough,
                label = { Text("Think it through") },
                leadingIcon = { Icon(Icons.Outlined.Psychology, null, Modifier.size(AssistChipDefaults.IconSize)) },
                modifier = Modifier.testTag("think_through"),
            )
        }
        if (onAsk == null) return@Row
        SuggestionChip(onClick = { onAsk("Make it shorter") }, label = { Text("Shorter") })
        SuggestionChip(onClick = { onAsk("Explain it more simply") }, label = { Text("Simpler") })
        if (turn.kind != TurnKind.QUESTION) return@Row
        val card = turn.card
        val topic = card?.entities?.firstOrNull()?.substringBefore(" (")
        if (onDraft != null && topic != null) {
            SuggestionChip(onClick = { onDraft("Compare $topic with ") }, label = { Text("Compare with…") }, modifier = Modifier.testTag("compare_with"))
        }
        // Other articles the answer drew on, from the main article's pack: a Q&A pack's titles are questions.
        // The chip drops the qualifier, so "Paris (film)" and "Paris (song)" would show the same label twice.
        val related = turn.sources.filter { it.packId == card?.top?.packId }.map { it.title }
            .filter { it != card?.top?.title && card?.entities?.contains(it) != true }
            .distinctBy { it.substringBefore(" (") }.filter { it.substringBefore(" (") != topic }
            // A chapter or subpage title ("Microbiology (Boundless): 12.1D: Vaccine Safety", "Book/Page") is no topic.
            .filter { it.length <= 32 && ':' !in it && '/' !in it }
        for (t in related.take(2)) {
            SuggestionChip(onClick = { onAsk("Tell me about $t") }, label = { Text("About ${t.substringBefore(" (")}") }, modifier = Modifier.testTag("related_topic"))
        }
    }
}

@Composable
private fun RetryButton(onRetry: () -> Unit) {
    TextButton(onClick = onRetry, modifier = Modifier.padding(top = 4.dp).testTag("retry")) {
        Icon(Icons.Outlined.Refresh, null, Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text("Try again")
    }
}

/** The answer with its numbered source list, for the clipboard or another app. */
private fun shareText(turn: Turn, withQuestion: Boolean): String = buildString {
    if (withQuestion) append(turn.query).append("\n\n")
    append(turn.answerText.trim())
    if (turn.sources.isNotEmpty()) {
        append("\n\nSources:\n")
        turn.sources.joinTo(this, "\n") {
            val credit = listOf(it.packTitle, it.license).filter { s -> s.isNotBlank() }.joinToString(", ")
            "[${it.n}] ${it.title}${if (it.section.isNotBlank()) " — ${it.section}" else ""} ($credit)" +
                if (it.sourceUrl.isNotBlank()) "\n    ${it.sourceUrl}" else ""
        }
    }
}

@Composable
fun InfoNote(text: String) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
            Icon(Icons.Outlined.Info, null, Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
fun ErrorNote(text: String) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth().testTag("error_note")) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
            Icon(Icons.Outlined.ErrorOutline, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onErrorContainer)
            Spacer(Modifier.width(10.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
        }
    }
}

/**
 * The model's reasoning in thinking mode. While it runs: a seconds count and a window on its newest lines.
 * After: one line, "Thought for 14 s", that opens the full reasoning.
 */
@Composable
private fun ThoughtBlock(turn: Turn) {
    var open by remember { mutableStateOf(false) }
    val c = MaterialTheme.colorScheme
    val live = !turn.thoughtDone
    val elapsed by produceState(0L, live) {
        while (live) {
            value = (System.currentTimeMillis() - turn.thinkStart).coerceAtLeast(0L)
            delay(250)
        }
    }
    val secs = (turn.thinkMs ?: elapsed) / 1000
    val turnDown by animateFloatAsState(if (open) 180f else 0f, tween(220), label = "chevron")
    Column(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).background(c.surfaceContainerLow)
            .clickable(enabled = !live) { open = !open }.padding(12.dp).animateContentSize().testTag("thought"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Psychology, null, tint = c.secondary, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                if (live) "Thinking · $secs s" else "Thought for $secs s",
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                color = c.secondary,
                modifier = Modifier.weight(1f),
            )
            if (!live) {
                Icon(
                    Icons.Outlined.KeyboardArrowDown,
                    if (open) "Hide the reasoning" else "Show the reasoning",
                    tint = c.secondary,
                    modifier = Modifier.size(20.dp).rotate(turnDown),
                )
            }
        }
        val thoughtStyle = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic)
        val shown by rememberReveal(turn, live) { turn.thought.length }
        val text = remember(turn.thought, shown) { plainThought(turn.thought.take(shown)) }
        if (live) {
            Spacer(Modifier.height(6.dp))
            ThoughtWindow(text, thoughtStyle)
        } else if (open) {
            Spacer(Modifier.height(6.dp))
            Text(text, style = thoughtStyle, color = c.onSurfaceVariant)
        }
    }
}

/** The reasoning without its Markdown marks: bold stars go, "* " list items get a bullet. */
private fun plainThought(s: String): String =
    s.replace("**", "").lines().joinToString("\n") { l -> l.replaceFirst(THOUGHT_BULLET, "$1• ") }

private val THOUGHT_BULLET = Regex("^(\\s*)[*-] ")

/** The newest lines of the reasoning, pinned to the bottom; older lines fade out under the top edge. */
@Composable
private fun ThoughtWindow(text: String, style: TextStyle) {
    val c = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    LaunchedEffect(Unit) { snapshotFlow { scroll.maxValue }.collect { scroll.scrollTo(it) } }
    Box(Modifier.fillMaxWidth().heightIn(max = 92.dp)) {
        Text(text, style = style, color = c.onSurfaceVariant, modifier = Modifier.verticalScroll(scroll, enabled = false))
        if (scroll.maxValue > 0) {
            val bg = c.surfaceContainerLow
            Box(Modifier.fillMaxWidth().height(28.dp).background(Brush.verticalGradient(listOf(bg, bg.copy(alpha = 0f)))))
        }
    }
}
