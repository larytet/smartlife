@file:Suppress("DEPRECATION")

package com.smartlife.relay.ui

import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.autofill.AutofillNode
import androidx.compose.ui.autofill.AutofillType
import androidx.compose.ui.platform.LocalAutofill
import androidx.compose.ui.platform.LocalAutofillTree

/**
 * Registers a text field with the platform autofill framework (Compose 1.7 has no semantics-based autofill yet).
 * When the field gains focus, Android asks the user's autofill service (Google, a password manager) for
 * suggestions such as the phone's e-mail address; the user taps one and [onFill] receives it.
 * Nothing is read silently: the app never sees an account the user did not pick.
 */
@OptIn(ExperimentalComposeUiApi::class)
fun Modifier.autofill(types: List<AutofillType>, onFill: (String) -> Unit): Modifier = composed {
    val autofill = LocalAutofill.current
    val tree = LocalAutofillTree.current
    val node = remember { AutofillNode(autofillTypes = types, onFill = onFill) }
    remember(node) { tree += node }
    this
        .onGloballyPositioned { node.boundingBox = it.boundsInWindow() }
        .onFocusChanged { state ->
            autofill?.run {
                if (state.isFocused) requestAutofillForNode(node) else cancelAutofillForNode(node)
            }
        }
}
