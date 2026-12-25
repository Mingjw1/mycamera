package com.mingjw.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.mingjw.camera.core.RawFormat
import com.mingjw.camera.core.SelectionPrefs

class QuickSettingsBottomSheet : BottomSheetDialogFragment() {
    var onApply: ((cameraId: String, hdrProfile: Long, eisMode: Int, mode: CameraMode) -> Unit)? = null

    private var cameraIds: List<String> = emptyList()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.sheet_quick_settings, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val cameraSpinner = view.findViewById<Spinner>(R.id.quick_camera_spinner)
        val modeSpinner = view.findViewById<Spinner>(R.id.quick_mode_spinner)
        val hdrSpinner = view.findViewById<Spinner>(R.id.quick_hdr_spinner)
        val eisSpinner = view.findViewById<Spinner>(R.id.quick_eis_spinner)
        val rawFormatSpinner = view.findViewById<Spinner>(R.id.quick_raw_format_spinner)
        val rawFormats = RawFormat.values().toList()
        val selectionPrefs = SelectionPrefs(requireContext())
        rawFormatSpinner.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            rawFormats.map { it.displayName }
        )
        rawFormatSpinner.setSelection(rawFormats.indexOf(selectionPrefs.rawFormat).coerceAtLeast(0))

        val manager = requireContext().getSystemService(Context.CAMERA_SERVICE) as CameraManager
        cameraIds = try {
            manager.cameraIdList.toList()
        } catch (_: SecurityException) {
            emptyList()
        }
        val cameraLabels = cameraIds.map { id ->
            val facing = try {
                when (manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                    CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                    else -> "EXTERNAL"
                }
            } catch (_: Exception) {
                "UNKNOWN"
            }
            "$id · $facing"
        }
        cameraSpinner.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            cameraLabels
        )

        val currentCamera = requireArguments().getString(ARG_CAMERA_ID)
        cameraIds.indexOf(currentCamera).takeIf { it >= 0 }?.let(cameraSpinner::setSelection)
        modeSpinner.setSelection(requireArguments().getInt(ARG_MODE, 0).coerceIn(0, 1))
        hdrSpinner.setSelection(if (requireArguments().getLong(ARG_HDR, DynamicRangeProfiles.STANDARD) == DynamicRangeProfiles.HLG10) 1 else 0)
        eisSpinner.setSelection(
            when (requireArguments().getInt(ARG_EIS, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)) {
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON -> 1
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION -> 2
                else -> 0
            }
        )

        view.findViewById<Button>(R.id.quick_advanced_button).setOnClickListener {
            dismiss()
            startActivity(android.content.Intent(requireContext(), SelectorActivity::class.java))
        }
        view.findViewById<Button>(R.id.quick_apply_button).setOnClickListener {
            val cameraId = cameraIds.getOrNull(cameraSpinner.selectedItemPosition) ?: currentCamera ?: "0"
            val hdr = if (hdrSpinner.selectedItemPosition == 1) {
                DynamicRangeProfiles.HLG10
            } else {
                DynamicRangeProfiles.STANDARD
            }
            val eis = when (eisSpinner.selectedItemPosition) {
                1 -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                2 -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                else -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            }
            val mode = if (modeSpinner.selectedItemPosition == 1) CameraMode.VIDEO else CameraMode.PHOTO
            selectionPrefs.rawFormat =
                rawFormats.getOrNull(rawFormatSpinner.selectedItemPosition) ?: RawFormat.DNG
            onApply?.invoke(cameraId, hdr, eis, mode)
            dismiss()
        }
    }

    companion object {
        private const val ARG_CAMERA_ID = "camera_id"
        private const val ARG_MODE = "mode"
        private const val ARG_HDR = "hdr"
        private const val ARG_EIS = "eis"

        fun newInstance(cameraId: String, mode: CameraMode, hdrProfile: Long, eisMode: Int) =
            QuickSettingsBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_CAMERA_ID, cameraId)
                    putInt(ARG_MODE, if (mode == CameraMode.VIDEO) 1 else 0)
                    putLong(ARG_HDR, hdrProfile)
                    putInt(ARG_EIS, eisMode)
                }
            }
    }
}
