package com.mydomain.android.ui.tv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mydomain.android.R
import com.mydomain.android.ScreenShare
import com.mydomain.android.core.Core
import com.mydomain.android.ui.LIcon
import com.mydomain.android.ui.PrimaryButton
import com.mydomain.android.ui.SoftButton
import com.mydomain.android.ui.SoftCard
import com.mydomain.android.ui.T

/**
 * While this TV's screen is shared (it may start without a press here): with
 * whom, Stop, and View only when they can also control it. Nothing otherwise.
 */
@Composable
fun TvSharingCard() {
    val viewers = ScreenShare.sharingWith
    if (viewers.isEmpty()) return
    SoftCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LIcon(R.drawable.ic_lucide_monitor, T.warning, 24.dp)
            Spacer(Modifier.width(12.dp))
            Text(
                stringResource(R.string.screen_share_now, viewers.joinToString { Core.peerName(it) }),
                style = MaterialTheme.typography.titleSmall, color = T.text,
            )
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PrimaryButton(stringResource(R.string.screen_share_stop), { viewers.forEach { ScreenShare.stopWith(it) } })
            if (ScreenShare.control) {
                SoftButton(stringResource(R.string.screen_view_only), { ScreenShare.allowControl(false) })
            }
        }
    }
}
