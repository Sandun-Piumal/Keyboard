package com.sinkeyboard.ime

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.sinkeyboard.data.PreferencesManager
import com.sinkeyboard.data.status.StatusSaver
import kotlinx.coroutines.launch

/**
 * Invisible trampoline that asks for access to WhatsApp's .Statuses folder the FIRST time
 * the user taps "Download status" in the keyboard (a keyboard is a Service and cannot show
 * a folder picker itself). It opens the system folder picker already pointed at the right
 * .Statuses folder for the app the keyboard is attached to, checks the user picked the
 * right folder, keeps the grant, remembers it, and finishes — which drops the user straight
 * back into WhatsApp, where the keyboard's status board reloads on its own.
 */
class StatusPermissionActivity : ComponentActivity() {

    companion object {
        const val EXTRA_PACKAGE = "pkg"
        private const val STATE_LAUNCHED = "picker_launched"
    }

    private var pkg: String = StatusSaver.PKG_WHATSAPP
    private var launched = false

    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val tree: Uri? = result.data?.data
        if (tree == null) {
            finish()
            return@registerForActivityResult
        }
        if (!StatusSaver.isValidStatusTree(tree, pkg)) {
            Toast.makeText(this, "Please choose the .Statuses folder", Toast.LENGTH_LONG).show()
            finish()
            return@registerForActivityResult
        }
        try {
            contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn't keep access to that folder", Toast.LENGTH_LONG).show()
            finish()
            return@registerForActivityResult
        }
        val prefs = PreferencesManager(applicationContext)
        kotlinx.coroutines.MainScope().launch {
            if (pkg == StatusSaver.PKG_BUSINESS) prefs.setStatusTreeBiz(tree.toString())
            else prefs.setStatusTreeWa(tree.toString())
            Toast.makeText(this@StatusPermissionActivity, "Allowed. Pick a status to download", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pkg = intent.getStringExtra(EXTRA_PACKAGE) ?: StatusSaver.PKG_WHATSAPP
        launched = savedInstanceState?.getBoolean(STATE_LAUNCHED) ?: false
        if (!launched && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            launched = true
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                putExtra("android.provider.extra.INITIAL_URI", StatusSaver.initialPickerUri(pkg))
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                )
            }
            try {
                picker.launch(intent)
            } catch (e: Exception) {
                Toast.makeText(this, "No file picker found on this phone", Toast.LENGTH_LONG).show()
                finish()
            }
        } else if (!launched) {
            finish()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_LAUNCHED, launched)
    }
}
