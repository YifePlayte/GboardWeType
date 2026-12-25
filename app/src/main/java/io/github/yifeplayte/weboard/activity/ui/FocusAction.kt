package io.github.yifeplayte.weboard.activity.ui

import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView

/** Returns an action that clears focus and hides the IME (for IME Done/confirm). */
@Composable
fun rememberDismissFocusAction(): () -> Unit {
    val focusManager = LocalFocusManager.current
    val context = LocalContext.current
    val view = LocalView.current
    val inputMethodManager = remember(context) {
        context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    }
    return remember(focusManager, view, inputMethodManager) {
        {
            focusManager.clearFocus()
            inputMethodManager?.hideSoftInputFromWindow(view.windowToken, 0)
        }
    }
}
