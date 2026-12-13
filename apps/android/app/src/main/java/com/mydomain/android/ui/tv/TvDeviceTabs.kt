package com.mydomain.android.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mydomain.android.ui.DeviceTab
import com.mydomain.android.ui.LIcon
import com.mydomain.android.ui.T

/**
 * A device page's tabs as a list down the left pane on a TV. Focus chooses
 * the tab (so the tiles on the right follow as you move down the list);
 * OK selects it too. Right goes into the tiles.
 */
@Composable
fun TvDeviceTabs(tabs: List<Triple<DeviceTab, String, Int>>, selected: DeviceTab, onSelect: (DeviceTab) -> Unit) {
    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        tabs.forEach { (t, label, icon) ->
            val on = t == selected
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(14.dp))
                    .background(if (on) T.accentBg else T.surface)
                    .onFocusChanged { if (it.hasFocus && !on) onSelect(t) }
                    .selectable(selected = on, role = Role.Tab, onClick = { onSelect(t) })
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LIcon(icon, if (on) T.accentFg else T.text2, 26.dp)
                Spacer(Modifier.width(14.dp))
                Text(
                    label, style = MaterialTheme.typography.titleSmall, color = if (on) T.accentFg else T.text2,
                    fontWeight = if (on) FontWeight.Bold else FontWeight.Medium, maxLines = 1,
                )
            }
        }
    }
}
