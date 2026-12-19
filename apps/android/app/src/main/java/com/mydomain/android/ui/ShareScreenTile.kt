package com.mydomain.android.ui

import androidx.compose.ui.Modifier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.mydomain.android.PeerPerms
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.mydomain.android.PhoneHelper
import com.mydomain.android.R
import com.mydomain.android.ScreenShare
import com.mydomain.android.SecureMode

/** Share this phone's screen with computer [node] ([name]): Android's own
 *  prompt first, every time; then the computer shows it. While it shares:
 *  Stop, and whether the computer may tap and swipe here (off at each
 *  start; needs the Accessibility helper). Its permission: whether that
 *  computer may see this screen without your sharing it from here (still
 *  with Android's prompt), off until you allow it. */
@Composable
fun ShareScreenTile(node: String, name: String) {
    val ctx = LocalContext.current
    val sharing = node in ScreenShare.sharingWith
    Tile(title = stringResource(R.string.screen_share_title)) {
        if (!sharing) {
            Muted(stringResource(R.string.screen_share_body, name))
            SoftButton(stringResource(R.string.screen_share_start, name), { ScreenShare.share(ctx, node) })
        } else {
            Muted(stringResource(R.string.screen_share_now, name), Modifier.announce())
            NearbyMediaBadge(node)
            if (PhoneHelper.instance != null) {
                SwitchRow(stringResource(R.string.screen_share_allow, name), ScreenShare.control, hint = stringResource(R.string.screen_share_allow_hint, name)) { ScreenShare.allowControl(it) }
            } else if (SecureMode.isOn(ctx)) {
                // Off on purpose: one tap to let the computer control it.
                Muted(stringResource(R.string.secure_share_needs_helper, name))
                SoftButton(stringResource(R.string.secure_turn_helper_on), { SecureMode.turnOff(ctx) })
            } else {
                Muted(stringResource(R.string.screen_share_needs_helper, name))
            }
            GhostButton(stringResource(R.string.screen_share_stop), { ScreenShare.stopWith(node) })
        }
        // Permissions: per device, off until allowed.
        var allowed by remember(node) { mutableStateOf(PeerPerms.screenAllowed(node)) }
        Muted(stringResource(R.string.perm_section))
        SwitchRow(stringResource(R.string.perm_screen_switch, name), allowed, hint = stringResource(R.string.perm_screen_hint, name)) {
            if (PeerPerms.setScreenAllowed(node, it)) allowed = it
        }
        var controlAlways by remember(node) { mutableStateOf(ScreenShare.controlAlways(ctx, node)) }
        SwitchRow(stringResource(R.string.perm_control_always_switch, name), controlAlways, hint = stringResource(R.string.perm_control_always_hint, name)) {
            ScreenShare.setControlAlways(ctx, node, it)
            controlAlways = it
        }
        var cameraLocked by remember(node) { mutableStateOf(PeerPerms.cameraLockedAllowed(node)) }
        SwitchRow(stringResource(R.string.perm_camera_locked_switch, name), cameraLocked, hint = stringResource(R.string.perm_camera_locked_hint, name)) {
            if (PeerPerms.setCameraLockedAllowed(node, it)) cameraLocked = it
        }
    }
}
