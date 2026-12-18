package org.cliprelay.ui

// Transparent trampoline: opens the system file picker and sends the chosen files to the Mac.
// Used by the in-app "Send files to Mac" button and the launcher shortcut.

import android.net.Uri
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class SendFilesActivity : AppCompatActivity() {
    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isEmpty()) {
            finish()
        } else {
            FileShareForwarder.forward(this, uris) { finish() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            picker.launch(arrayOf("*/*"))
        }
    }
}
