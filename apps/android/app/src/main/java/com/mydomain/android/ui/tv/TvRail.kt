package com.mydomain.android.ui.tv

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mydomain.android.ui.LIcon
import com.mydomain.android.ui.T
import com.mydomain.android.ui.logoRes

/** One stop on the navigation rail. [badge]: how many (0: none; -1: a plain dot). */
class RailItem(
    @DrawableRes val icon: Int,
    val label: String,
    val selected: Boolean,
    val badge: Int = 0,
    /** Read out with the item (a badge's meaning). */
    val state: String? = null,
    val onClick: () -> Unit,
)

private val RAIL_COLLAPSED = 80.dp
private val RAIL_EXPANDED = 340.dp

/**
 * The TV's navigation rail, down the left edge: icons only until it has
 * focus, then icons and labels (it opens over the content, which doesn't
 * move). [top] items first (the tabs), [bottom] ones at the foot (Messages,
 * Settings). The selected item takes focus when the rail is entered, and
 * Right (or the content's own Back) leaves it; [onFocusChange] says
 * whether the rail holds focus.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvRail(top: List<RailItem>, bottom: List<RailItem>, onFocusChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    val width by animateDpAsState(if (expanded) RAIL_EXPANDED else RAIL_COLLAPSED, tween(160), label = "rail")
    val entryReq = remember { FocusRequester() }
    // Reserve the collapsed width; the expanded panel overlaps the content.
    Box(modifier.width(RAIL_COLLAPSED).fillMaxHeight()) {
        Column(
            // Anchored to the left edge: a wider child is otherwise centred
            // on the 80 dp slot and its left part falls off the screen.
            Modifier.wrapContentWidth(Alignment.Start, unbounded = true).width(width).fillMaxHeight()
                // Solid, so the content it covers doesn't show through the labels.
                .background(if (expanded) T.bar.copy(alpha = 1f) else Color.Transparent)
                .padding(vertical = TvSafeVertical, horizontal = 12.dp)
                .onFocusChanged { expanded = it.hasFocus; onFocusChange(it.hasFocus) }
                .focusProperties { enter = { entryReq } }
                .focusGroup(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Image(painterResource(logoRes()), null, Modifier.padding(start = 8.dp, bottom = 12.dp).size(48.dp))
            top.forEach { RailEntry(it, if (it.selected) Modifier.focusRequester(entryReq) else Modifier) }
            Spacer(Modifier.weight(1f))
            bottom.forEach { RailEntry(it, Modifier) }
        }
    }
}

@Composable
private fun RailEntry(item: RailItem, modifier: Modifier) {
    val color = if (item.selected) T.accentFg else T.text2
    Row(
        modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(14.dp))
            .background(if (item.selected) T.accentBg else Color.Transparent)
            .semantics(mergeDescendants = true) {
                this.selected = item.selected
                item.state?.let { contentDescription = it }
            }
            .clickable(role = Role.Tab, onClick = item.onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (item.badge != 0) {
            BadgedBox(badge = {
                Badge(containerColor = if (T.isLight) T.danger else Color(0xFFE11D48), contentColor = Color.White) {
                    if (item.badge > 0) Text(if (item.badge > 99) "99+" else "${item.badge}", style = MaterialTheme.typography.labelMedium)
                }
            }) { LIcon(item.icon, color, 28.dp) }
        } else {
            LIcon(item.icon, color, 28.dp)
        }
        Spacer(Modifier.width(16.dp))
        Text(
            item.label, style = MaterialTheme.typography.titleSmall, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis, softWrap = false,
            fontWeight = if (item.selected) FontWeight.Bold else FontWeight.Medium,
        )
    }
}
