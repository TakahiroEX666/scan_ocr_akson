package com.aksonocr.scan.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.aksonocr.scan.BuildConfig
import com.aksonocr.scan.R
import com.aksonocr.scan.databinding.FragmentResultBinding
import com.aksonocr.scan.domain.ScanMode
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Result screen: raw transcript + parsed ID-card fields, all editable.
 *
 * The confirm button re-validates the (possibly hand-edited) citizen id with the Mod-11
 * checksum before storing the values back into the ViewModel.
 */
class ResultFragment : Fragment(R.layout.fragment_result) {

    private var _binding: FragmentResultBinding? = null
    private val binding get() = _binding!!

    private val viewModel: OcrViewModel by activityViewModels()

    /** Guards against overwriting manual edits when the state re-emits. */
    private var renderedRawText: String? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        _binding = FragmentResultBinding.bind(view)

        binding.buttonCopy.setOnClickListener { copyRawText() }
        binding.buttonConfirm.setOnClickListener { validateAndConfirm() }
        binding.buttonRescan.setOnClickListener {
            val host = activity as? com.aksonocr.scan.MainActivity
            if (host != null) host.backToCamera() else parentFragmentManager.popBackStack()
        }

        render(viewModel.resultState.value)

        // Debug harness entry: long-press the debug line to open the OCR Lab (debug builds only,
        // and the activity refuses to run in a release build even if it is reached).
        binding.debugInfo.setOnLongClickListener {
            if (!BuildConfig.DEBUG) return@setOnLongClickListener false
            startActivity(Intent(requireContext(), LabActivity::class.java))
            true
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.resultState.collect { render(it) }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun render(state: ResultUiState) {
        val binding = _binding ?: return
        // Only re-fill the form when a new scan produced new text.
        if (renderedRawText == state.rawText) return
        renderedRawText = state.rawText

        binding.rawTextInput.setText(state.rawText)
        binding.citizenIdInput.setText(state.citizenId.orEmpty())
        binding.fullNameInput.setText(
            listOfNotNull(state.prefix, state.fullName).joinToString(" ").trim(),
        )
        binding.birthDateInput.setText(state.birthDate.orEmpty())
        binding.addressInput.setText(state.address.orEmpty())

        binding.idFieldsGroup.visibility =
            if (state.mode == ScanMode.ID_CARD) View.VISIBLE else View.GONE

        val showWarning = state.needsReview || state.issues.isNotEmpty()
        binding.warningText.visibility = if (showWarning) View.VISIBLE else View.GONE
        binding.warningText.text = if (state.issues.isNotEmpty()) {
            state.issues.joinToString("\n")
        } else {
            getString(R.string.result_needs_review)
        }

        binding.debugInfo.text = buildString {
            append(
                String.format(
                    Locale.US,
                    "mode=%s lines=%d avgConf=%.3f %d ms%s",
                    state.mode.name,
                    state.lineCount,
                    state.averageConfidence,
                    state.durationMs,
                    if (state.confirmed) " confirmed" else "",
                ),
            )
            // The finance pipeline's one-line verdict (doc type, amount, direction, decision).
            val summary = state.moneySummary
            if (summary.isNotEmpty()) {
                append("\n").append(summary)
            }
        }
    }

    private fun validateAndConfirm() {
        val binding = _binding ?: return
        val state = viewModel.resultState.value

        if (state.mode == ScanMode.ID_CARD) {
            val citizenId = binding.citizenIdInput.text?.toString().orEmpty()
            if (!viewModel.isCitizenIdValid(citizenId)) {
                binding.citizenIdInput.error = getString(R.string.checksum_invalid)
                Toast.makeText(requireContext(), R.string.result_needs_review, Toast.LENGTH_LONG)
                    .show()
                return
            }
            binding.citizenIdInput.error = null
            viewModel.markConfirmed(
                rawText = binding.rawTextInput.text?.toString().orEmpty(),
                citizenId = citizenId,
                fullName = binding.fullNameInput.text?.toString().orEmpty(),
                birthDate = binding.birthDateInput.text?.toString().orEmpty(),
                address = binding.addressInput.text?.toString().orEmpty(),
            )
        } else {
            viewModel.markConfirmed(
                rawText = binding.rawTextInput.text?.toString().orEmpty(),
                citizenId = "",
                fullName = "",
                birthDate = "",
                address = "",
            )
        }

        binding.warningText.visibility = View.GONE
        Toast.makeText(requireContext(), R.string.result_confirmed, Toast.LENGTH_SHORT).show()
    }

    private fun copyRawText() {
        val text = _binding?.rawTextInput?.text?.toString().orEmpty()
        if (text.isBlank()) return
        val clipboard = requireContext()
            .getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))
        Toast.makeText(requireContext(), R.string.copied, Toast.LENGTH_SHORT).show()
    }
}
