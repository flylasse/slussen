package slussen.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import slussen.app.ui.theme.SlussenColors

/**
 * An overlay over the list the Operator is working in (NFR-024): the list stays where it is underneath. System back, a tap
 * outside and a swipe down close it with [onClose], but not while [canLeave] is false, a decision being on its way (NFR-023).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OverlaySheet(onClose: () -> Unit, canLeave: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    val leave by rememberUpdatedState(canLeave)
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { it != SheetValue.Hidden || leave })
    ModalBottomSheet(
        onDismissRequest = { if (leave) onClose() },
        sheetState = state,
        containerColor = SlussenColors.Surface,
        contentColor = SlussenColors.Text,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = canLeave),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            content = content,
        )
    }
}

/** One complete choice of an overlay (`review-decision.html#possible-import`): one tap stores it (NFR-024). */
@Composable
fun ChoiceView(title: String, effect: String?, enabled: Boolean, onChoose: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(SlussenColors.Surface2)
            .clickable(enabled = enabled, role = Role.Button, onClick = onChoose)
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(title, color = if (enabled) SlussenColors.Blue else SlussenColors.Text3, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        effect?.let { Text(it, color = SlussenColors.Text2, fontSize = 12.sp, lineHeight = 15.sp) }
    }
}

/** What a decision just stored came to, over the end of the list it was taken on (`review-decision.html#decided`); a tap puts it away. */
@Composable
fun AnswerStrip(text: String, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(8.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(SlussenColors.Surface2)
            .clickable(onClickLabel = "put this away", onClick = onDismiss)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = SlussenColors.Teal, fontSize = 12.sp, lineHeight = 16.sp)
    }
}

/** An action on a line of text (`budget.html`, Read again): it takes no row of its own. */
@Composable
fun InlineAction(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Row(
        modifier = modifier.heightIn(min = 36.dp).clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = if (enabled) SlussenColors.Blue else SlussenColors.Text2, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}
