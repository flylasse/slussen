package slussen.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import slussen.app.ui.BalancesUi
import slussen.app.ui.CardChip
import slussen.app.ui.ChipTone
import slussen.app.ui.budget.RemedyAction
import slussen.app.ui.theme.SlussenColors

/**
 * A card of the mockups: surface, thin border, rounded corners. With [onOpen] the whole card is one button that does what
 * [opens] says; a control inside it keeps its own tap.
 */
@Composable
fun SlussenCard(
    modifier: Modifier = Modifier,
    border: Color = SlussenColors.Line,
    opens: String? = null,
    onOpen: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .background(SlussenColors.Surface, RoundedCornerShape(10.dp))
            .border(BorderStroke(1.dp, border), RoundedCornerShape(10.dp))
            .then(
                if (onOpen == null) Modifier
                else Modifier.clip(RoundedCornerShape(10.dp)).clickable(onClickLabel = opens, role = Role.Button, onClick = onOpen),
            )
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        content = content,
    )
}

/** A banner of the mockups: amber for warnings, red for blocked Uploads, blue for information. */
@Composable
fun Banner(title: String, detail: String?, background: Color = SlussenColors.AmberBackground, accent: Color = SlussenColors.Amber) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .background(background, RoundedCornerShape(10.dp))
            .padding(12.dp),
    ) {
        Text(title, color = accent, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
        if (detail != null) Text(detail, color = SlussenColors.Text2, fontSize = 12.sp)
    }
}

@Composable
fun SectionTitle(text: String) {
    Text(
        text.uppercase(),
        color = SlussenColors.Text3,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
    )
}

@Composable
fun Muted(text: String) {
    Text(text, color = SlussenColors.Text2, fontSize = 12.sp)
}

@Composable
fun ScreenTitle(title: String, subtitle: String? = null, onBack: (() -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) TextButton(onClick = onBack) { Text("‹", fontSize = 20.sp, color = SlussenColors.Text2) }
        Column {
            Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = SlussenColors.Text)
            if (subtitle != null) Text(subtitle, fontSize = 12.sp, color = SlussenColors.Text2)
        }
    }
}

/** A Blocked Reason with its remedy (UC-008 BR-006, A6): available remedies start their use case. */
@Composable
fun BlockedReasonLine(text: String, action: RemedyAction?, onRemedy: (RemedyAction) -> Unit, advice: String? = null) {
    Column(modifier = Modifier.padding(top = 4.dp)) {
        Text(text, color = SlussenColors.Amber, fontSize = 12.sp)
        if (advice != null) Text(advice, color = SlussenColors.Text2, fontSize = 12.sp)
        if (action != null) {
            OutlinedButton(onClick = { onRemedy(action) }, enabled = action.available) { Text(action.title) }
            if (action.note != null) Text(action.note, color = SlussenColors.Text3, fontSize = 11.sp)
        }
    }
}

/** The chips of a card in the mockups; they go on to a next line where one is full. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Chips(chips: List<CardChip>) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        chips.forEach { chip ->
            val (text, background) = when (chip.tone) {
                ChipTone.Plain -> SlussenColors.Text2 to SlussenColors.Surface2
                ChipTone.Good -> SlussenColors.Green to SlussenColors.GreenBackground
                ChipTone.Attention -> SlussenColors.Amber to SlussenColors.AmberBackground
            }
            Text(
                chip.text, color = text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.background(background, RoundedCornerShape(5.dp)).padding(horizontal = 7.dp, vertical = 2.dp),
            )
        }
    }
}

/**
 * UC-008 step 7 (S-B-137): each balance on a line of its own, its amount in bold at the right edge; an amount that has no
 * room beside its name, with large text, goes below it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Balances(balances: BalancesUi) {
    Column(modifier = Modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        balances.lines.forEach { line ->
            FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.padding(end = 8.dp)) {
                    Text(line.name, color = SlussenColors.Text2, fontSize = 13.sp, lineHeight = 17.sp)
                    line.time?.let { Text(it, color = SlussenColors.Text2, fontSize = 11.sp, lineHeight = 14.sp) }
                }
                if (line.known) {
                    Text(line.value, color = SlussenColors.Text, fontWeight = FontWeight.Bold, fontSize = 18.sp, style = TextStyle(fontFeatureSettings = "tnum"))
                } else {
                    Text(line.value, color = SlussenColors.Text2, fontSize = 13.sp)
                }
            }
        }
        balances.note?.let { Text(it, color = if (balances.warns) SlussenColors.Amber else SlussenColors.Text2, fontSize = 12.sp) }
    }
}

/** A link inside a card that opens something else than the card does. */
@Composable
fun CardLink(text: String, onOpen: () -> Unit) {
    Row(
        modifier = Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onOpen),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = SlussenColors.Blue, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** A line that opens something when tapped. */
@Composable
fun NavigationLine(title: String, detail: String?, onOpen: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(vertical = 8.dp),
    ) {
        Text(title, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold)
        if (detail != null) Text(detail, color = SlussenColors.Text2, fontSize = 12.sp)
    }
}

/** NFR-023: a screen that could not be shown says why with its next action: Try again, and Back where it has one. */
@Composable
fun NotShown(text: String, onTryAgain: () -> Unit, onBack: (() -> Unit)? = null) {
    Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
        Text(text, color = SlussenColors.Text, fontSize = 13.sp)
        Row {
            OutlinedButton(onClick = onTryAgain) { Text("Try again") }
            if (onBack != null) TextButton(onClick = onBack) { Text("Back") }
        }
    }
}
