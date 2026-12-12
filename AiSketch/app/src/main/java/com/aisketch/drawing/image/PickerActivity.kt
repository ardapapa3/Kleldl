package com.aisketch.drawing.image

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.aisketch.drawing.SketchApp
import kotlinx.coroutines.launch

/**
 * Transparent activity whose only job is to show the system Photo Picker (no storage permission
 * needed) and hand the chosen image to the drawing pipeline. A service cannot host the picker,
 * so the overlay's "Upload Image" button starts this activity.
 */
class PickerActivity : ComponentActivity() {

    private val picker = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        handle(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
    }

    private fun handle(uri: Uri?) {
        if (uri == null) {
            finish()
            return
        }
        val controller = (application as SketchApp).container.controller
        lifecycleScope.launch {
            // Copy first, while the picker's URI grant is guaranteed to be valid.
            controller.importPickedImage(uri)
            finish()
        }
    }
}
