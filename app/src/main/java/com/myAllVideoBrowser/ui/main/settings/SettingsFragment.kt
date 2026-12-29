package com.myAllVideoBrowser.ui.main.settings

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.databinding.Observable
import androidx.fragment.app.FragmentContainerView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.myAllVideoBrowser.R
import com.myAllVideoBrowser.contentblock.ContentBlockEngineStatus
import com.myAllVideoBrowser.contentblock.ContentBlockManager
import com.myAllVideoBrowser.contentblock.ContentBlockState
import com.myAllVideoBrowser.databinding.FragmentSettingsBinding
import com.myAllVideoBrowser.ui.main.base.BaseFragment
import com.myAllVideoBrowser.ui.main.home.MainActivity
import com.myAllVideoBrowser.ui.main.migration.MigrationCenterFragment
import com.myAllVideoBrowser.ui.main.proxies.ProxiesFragment
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.IntentUtil
import com.myAllVideoBrowser.util.SharedPrefHelper
import com.myAllVideoBrowser.util.SystemUtil
import com.myAllVideoBrowser.util.VideoDetectionThresholdSlider
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject
import kotlinx.coroutines.launch

class SettingsFragment : BaseFragment() {

    companion object {
        fun newInstance() = SettingsFragment()
    }

    @Inject
    lateinit var fileUtil: FileUtil

    @Inject
    lateinit var intentUtil: IntentUtil

    @Inject
    lateinit var systemUtil: SystemUtil

    @Inject
    lateinit var mainActivity: MainActivity

    @Inject
    lateinit var viewModelFactory: ViewModelProvider.Factory

    @Inject
    lateinit var contentBlockManager: ContentBlockManager

    private lateinit var dataBinding: FragmentSettingsBinding
    private lateinit var settingsViewModel: SettingsViewModel

    private var lastSavedRegularThreadsCount = -1

    private var detectionAdvancedExpanded = false
    private var downloadingAdvancedExpanded = false
    private var settingsSearchQuery = ""
    private val settingViews = mutableMapOf<Int, View>()
    private var pendingCookieExportContent: String = ""

    private val pickCookieProfileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) {
            return@registerForActivityResult
        }
        importCookieProfile(uri)
    }

    private val exportCookieProfileLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri == null) {
            return@registerForActivityResult
        }
        exportCookieProfile(uri)
    }

    private val thresholdCallback = object : Observable.OnPropertyChangedCallback() {
        @SuppressLint("SetTextI18n")
        override fun onPropertyChanged(sender: Observable?, propertyId: Int) {
            if (!isAdded) {
                return
            }
            val currentThreshold = settingsViewModel.videoDetectionThreshold.get()
            val readableSize = FileUtil.getFileSizeReadable(currentThreshold.toDouble())
            dataBinding.videoDetectionThresholdText.text =
                getString(R.string.video_detection_threshold) + " $readableSize"
        }
    }

    private val storageTypeCallback = object : Observable.OnPropertyChangedCallback() {
        override fun onPropertyChanged(sender: Observable?, propertyId: Int) {
            if (!isAdded) return
            val newCheckId = when (settingsViewModel.storageType.get()) {
                StorageType.SD -> R.id.option_sd_card
                StorageType.HIDDEN -> R.id.option_hidden_folder
                StorageType.HIDDEN_SD -> R.id.option_sd_app_folder
                else -> -1
            }
            if (newCheckId != -1 && dataBinding.storageOptions.checkedRadioButtonId != newCheckId) {
                dataBinding.storageOptions.check(newCheckId)
            }
        }
    }

    private val shortVideoDurationCallback = object : Observable.OnPropertyChangedCallback() {
        override fun onPropertyChanged(sender: Observable?, propertyId: Int) {
            if (!isAdded) {
                return
            }
            val seconds = settingsViewModel.shortVideoFilterDurationSeconds.get()
            dataBinding.shortVideoDurationText.text =
                getString(R.string.short_video_filter_duration, seconds)
        }
    }

    private val searchEngineCallback = object : Observable.OnPropertyChangedCallback() {
        override fun onPropertyChanged(sender: Observable?, propertyId: Int) {
            if (!isAdded) {
                return
            }
            dataBinding.tvSearchEngineSummary.text = getSearchEngineLabel(
            settingsViewModel.searchEngine.get() ?: SharedPrefHelper.DEFAULT_SEARCH_ENGINE
            )
        }
    }

    private val contentBlockEnabledCallback = object : Observable.OnPropertyChangedCallback() {
        override fun onPropertyChanged(sender: Observable?, propertyId: Int) {
            contentBlockManager.onEnabledChanged(settingsViewModel.isAdBlockingEnabled.get())
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        settingsViewModel = mainActivity.settingsViewModel
        dataBinding = FragmentSettingsBinding.inflate(inflater, container, false)
        dataBinding.viewModel = settingsViewModel
        dataBinding.lifecycleOwner = viewLifecycleOwner

        return dataBinding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupSliderListeners()
        setupRadioGroupListener()
        setupAdvancedSections()
        setupSettingsSearch()
        setupSecondTierSettings()
        setupTextUpdateCallbacks()
        handleUIEvents()
        setupContentBlockStatus()
        dataBinding.layoutSearchEngine.setOnClickListener {
            showSearchEngineDialog()
        }
        dataBinding.layoutProxySettings.setOnClickListener {
            settingsViewModel.openProxySettings()
        }
        dataBinding.layoutMigrationCenter.setOnClickListener {
            settingsViewModel.openMigrationCenter()
        }

        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) {
            parentFragmentManager.popBackStack()
        }

        settingsViewModel.start()
    }

    private fun setupContentBlockStatus() {
        settingsViewModel.isAdBlockingEnabled.addOnPropertyChangedCallback(
            contentBlockEnabledCallback
        )
        contentBlockEnabledCallback.onPropertyChanged(null, 0)
        dataBinding.buttonUpdateContentBlockRules.setOnClickListener {
            if (!contentBlockManager.state.value.isUpdating) {
                viewLifecycleOwner.lifecycleScope.launch {
                    contentBlockManager.updateRules()
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                contentBlockManager.state.collect(::renderContentBlockState)
            }
        }
    }

    private fun renderContentBlockState(state: ContentBlockState) {
        dataBinding.contentBlockStatus.setText(
            when (state.status) {
                ContentBlockEngineStatus.DISABLED -> R.string.content_block_status_disabled
                ContentBlockEngineStatus.INITIALIZING -> R.string.content_block_status_initializing
                ContentBlockEngineStatus.UPDATING -> R.string.content_block_status_updating
                ContentBlockEngineStatus.BUNDLED -> R.string.content_block_status_bundled
                ContentBlockEngineStatus.UP_TO_DATE -> R.string.content_block_status_up_to_date
                ContentBlockEngineStatus.STALE -> R.string.content_block_status_stale
                ContentBlockEngineStatus.UPDATE_FAILED -> R.string.content_block_status_update_failed
                ContentBlockEngineStatus.ENGINE_FAILED -> R.string.content_block_status_engine_failed
                ContentBlockEngineStatus.FALLBACK -> R.string.content_block_status_fallback
            }
        )
        dataBinding.contentBlockMetadata.text = when {
            state.rulesVersion.isBlank() -> getString(R.string.content_block_rules_not_ready)
            state.updatedAtEpochMillis > 0L -> getString(
                R.string.content_block_rules_metadata,
                state.rulesVersion,
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                    .format(Date(state.updatedAtEpochMillis))
            )
            else -> getString(R.string.content_block_rules_version, state.rulesVersion)
        }
        dataBinding.contentBlockCount.text = getString(
            R.string.content_block_blocked_count,
            state.blockedRequests
        )
        dataBinding.contentBlockError.text = state.lastError?.let {
            getString(R.string.content_block_last_error, it)
        }.orEmpty()
        dataBinding.contentBlockError.isVisible = !state.lastError.isNullOrBlank()
        dataBinding.buttonUpdateContentBlockRules.isEnabled = !state.isUpdating
        dataBinding.buttonUpdateContentBlockRules.setText(
            if (state.isUpdating) {
                R.string.content_block_updating_rules
            } else {
                R.string.content_block_update_rules
            }
        )
    }

    override fun onDestroyView() {
        settingViews.clear()
        settingsViewModel.isAdBlockingEnabled.removeOnPropertyChangedCallback(
            contentBlockEnabledCallback
        )
        settingsViewModel.stop()
        thresholdCallback.let {
            settingsViewModel.videoDetectionThreshold.removeOnPropertyChangedCallback(
                it
            )
        }
        searchEngineCallback.let {
            settingsViewModel.searchEngine.removeOnPropertyChangedCallback(it)
        }
        storageTypeCallback.let { settingsViewModel.storageType.removeOnPropertyChangedCallback(it) }
        shortVideoDurationCallback.let {
            settingsViewModel.shortVideoFilterDurationSeconds.removeOnPropertyChangedCallback(it)
        }
        super.onDestroyView()
    }

    private fun setupSliderListeners() {
        // Regular (direct) download threads: 0..15
        dataBinding.seekBarRegular.value =
            settingsViewModel.regularThreadsCount.get().coerceIn(0, 15).toFloat()
        dataBinding.seekBarRegular.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                val progress = value.toInt()
                settingsViewModel.setRegularThreadsCount(progress)

                if (lastSavedRegularThreadsCount == 1 && progress > 1) {
                    context?.let { showDownloadWarningDialog(it) }
                }
                lastSavedRegularThreadsCount = progress
            }
        }

        // M3U8 download threads: 0..15
        dataBinding.seekBarM3u8.value =
            settingsViewModel.m3u8ThreadsCount.get().coerceIn(0, 15).toFloat()
        dataBinding.seekBarM3u8.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                settingsViewModel.setM3u8ThreadsCount(value.toInt())
            }
        }

        // Concurrent downloads: 0..5
        dataBinding.seekBarMaxConcurrentDownloads.value =
            settingsViewModel.maxConcurrentDownloads.get().coerceIn(0, 5).toFloat()
        dataBinding.seekBarMaxConcurrentDownloads.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                settingsViewModel.setMaxConcurrentDownloads(value.toInt())
            }
        }

        // Detection threshold: slider runs 0..100 (percent of the 50 MB cap) to stay
        // inside Slider's float precision; bytes are derived on change.
        dataBinding.seekBarVideoDetectionThreshold.value = VideoDetectionThresholdSlider
            .toSliderValue(settingsViewModel.videoDetectionThreshold.get())
        dataBinding.seekBarVideoDetectionThreshold.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                settingsViewModel.setVideoDetectionThreshold(
                    VideoDetectionThresholdSlider.toBytes(value)
                )
            }
        }

        // Short-video filter: slider 0..115 maps to 5..120 seconds
        dataBinding.seekBarShortVideoDuration.value =
            (settingsViewModel.shortVideoFilterDurationSeconds.get() - 5)
                .coerceIn(0, 115).toFloat()
        dataBinding.seekBarShortVideoDuration.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                settingsViewModel.setShortVideoFilterDurationSeconds(value.toInt() + 5)
            }
        }
    }

    private fun setupRadioGroupListener() {
        storageTypeCallback.let { settingsViewModel.storageType.addOnPropertyChangedCallback(it) }
        storageTypeCallback.onPropertyChanged(null, 0)
    }

    private fun setupAdvancedSections() {
        with(dataBinding) {
            val detection = View.OnClickListener {
                detectionAdvancedExpanded = !detectionAdvancedExpanded
                applySettingsSearchFilter()
            }
            val downloading = View.OnClickListener {
                downloadingAdvancedExpanded = !downloadingAdvancedExpanded
                applySettingsSearchFilter()
            }
            detectionAdvancedHeader.setOnClickListener(detection)
            detectionAdvancedToggle.setOnClickListener(detection)
            downloadingAdvancedHeader.setOnClickListener(downloading)
            downloadingAdvancedToggle.setOnClickListener(downloading)
            settingsSearchQuery = settingsSearchInput.text?.toString().orEmpty()
        }
        applySettingsSearchFilter()
    }

    private fun setupSettingsSearch() {
        dataBinding.settingsSearchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                settingsSearchQuery = s?.toString().orEmpty()
                applySettingsSearchFilter()
            }

            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun setupSecondTierSettings() {
        dataBinding.filenameTemplateInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                settingsViewModel.setFilenameTemplate(s?.toString().orEmpty())
            }

            override fun afterTextChanged(s: Editable?) {}
        })
        dataBinding.buttonResetFilenameTemplate.setOnClickListener {
            settingsViewModel.resetFilenameTemplate()
            dataBinding.filenameTemplateInput.setText(com.myAllVideoBrowser.util.DownloadFilenameTemplate.DEFAULT_TEMPLATE)
        }
        dataBinding.buttonUpdateYtdlp.setOnClickListener {
            settingsViewModel.updateYtdlpStable()
        }
        dataBinding.buttonImportCookieProfile.setOnClickListener {
            settingsViewModel.requestCookieImport()
        }
        dataBinding.buttonExportCookieProfile.setOnClickListener {
            settingsViewModel.requestCookieExport()
        }
    }

    private fun applySettingsSearchFilter() {
        val visibility = SettingsCatalog.visibility(
            settingsSearchQuery, detectionAdvancedExpanded, downloadingAdvancedExpanded
        ) { id ->
            if (id == R.string.short_video_filter_duration) {
                getString(id, settingsViewModel.shortVideoFilterDurationSeconds.get())
            } else getString(id)
        }
        with(dataBinding) {
            visibility.rows.forEach { (id, visible) ->
                settingViews.getOrPut(id) { requireNotNull(root.findViewById<View>(id)) }.isVisible = visible
            }
            settingsNoResults.isVisible = visibility.noResults
            if (settingsSearchQuery.isBlank()) {
                detectionAdvancedToggle.setText(
                    if (detectionAdvancedExpanded) R.string.settings_hide_advanced else R.string.settings_show_advanced
                )
                downloadingAdvancedToggle.setText(
                    if (downloadingAdvancedExpanded) R.string.settings_hide_advanced else R.string.settings_show_advanced
                )
            }
        }
    }

    private fun handleUIEvents() {
        settingsViewModel.clearCookiesEvent.observe(viewLifecycleOwner) {
            systemUtil.clearCookies(context)
        }
        settingsViewModel.openVideoFolderEvent.observe(viewLifecycleOwner) {
            intentUtil.openVideoFolder(context, fileUtil.folderDir.path)
        }
        settingsViewModel.openProxySettingsEvent.observe(viewLifecycleOwner) {
            navigateToProxies()
        }
        settingsViewModel.openMigrationCenterEvent.observe(viewLifecycleOwner) {
            navigateToMigrationCenter()
        }
        settingsViewModel.openCookieImportEvent.observe(viewLifecycleOwner) {
            pickCookieProfileLauncher.launch(arrayOf("text/plain", "application/octet-stream", "*/*"))
        }
        settingsViewModel.openCookieExportEvent.observe(viewLifecycleOwner) { content ->
            pendingCookieExportContent = content
            exportCookieProfileLauncher.launch("surfsave-cookie-profiles.txt")
        }

        settingsViewModel.confirmPrivateStorageEvent.observe(viewLifecycleOwner) { type ->
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.settings_storage_confirm_title)
                .setMessage(R.string.settings_storage_confirm_message)
                .setPositiveButton(R.string.settings_storage_confirm_positive) { _, _ ->
                    settingsViewModel.confirmPrivateStorage(type)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        settingsViewModel.privateVideoMoveEvent.observe(viewLifecycleOwner) { result ->
            val message = if (result.failedCount > 0) {
                getString(
                    R.string.settings_storage_move_result_partial,
                    result.movedCount,
                    result.failedCount
                )
            } else {
                getString(R.string.settings_storage_move_result, result.movedCount)
            }
            Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
        }

        settingsViewModel.privateVideoMoveFailedEvent.observe(viewLifecycleOwner) {
            Toast.makeText(
                requireContext(),
                R.string.settings_storage_move_failed,
                Toast.LENGTH_LONG
            ).show()
        }

        searchEngineCallback.let { settingsViewModel.searchEngine.addOnPropertyChangedCallback(it) }
        searchEngineCallback.onPropertyChanged(null, 0)
    }

    override fun onResume() {
        super.onResume()
        settingsViewModel.refreshStorageInfo()
    }

    private fun setupTextUpdateCallbacks() {
        thresholdCallback.let {
            settingsViewModel.videoDetectionThreshold.addOnPropertyChangedCallback(
                it
            )
        }
        shortVideoDurationCallback.let {
            settingsViewModel.shortVideoFilterDurationSeconds.addOnPropertyChangedCallback(it)
        }

        thresholdCallback.onPropertyChanged(null, 0)
        shortVideoDurationCallback.onPropertyChanged(null, 0)
    }

    private fun showSearchEngineDialog() {
        val engines = SharedPrefHelper.SearchEngine.entries.toTypedArray()
        val labels = engines.map { getSearchEngineLabel(it) }.toTypedArray()
        val current = settingsViewModel.searchEngine.get() ?: SharedPrefHelper.DEFAULT_SEARCH_ENGINE
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.search_engine)
            .setSingleChoiceItems(labels, engines.indexOf(current).coerceAtLeast(0)) { dialog, which ->
                settingsViewModel.setSearchEngine(engines[which])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.all_text_cancel, null)
            .show()
    }

    private fun getSearchEngineLabel(engine: SharedPrefHelper.SearchEngine): String {
        return getString(
            when (engine) {
                SharedPrefHelper.SearchEngine.BING -> R.string.search_engine_bing
                SharedPrefHelper.SearchEngine.DUCKDUCKGO -> R.string.search_engine_duckduckgo
                SharedPrefHelper.SearchEngine.BAIDU -> R.string.search_engine_baidu
                SharedPrefHelper.SearchEngine.GOOGLE -> R.string.search_engine_google
            }
        )
    }

    private fun importCookieProfile(uri: Uri) {
        val displayName = resolveDisplayName(uri)
        val content = requireContext().contentResolver.openInputStream(uri)?.use { input ->
            input.readBytes().toString(Charsets.UTF_8)
        }.orEmpty()
        settingsViewModel.importCookieProfile(displayName, content)
    }

    private fun exportCookieProfile(uri: Uri) {
        requireContext().contentResolver.openOutputStream(uri, "w")?.use { output ->
            output.write(pendingCookieExportContent.toByteArray(Charsets.UTF_8))
        }
        pendingCookieExportContent = ""
    }

    private fun resolveDisplayName(uri: Uri): String {
        return requireContext().contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) cursor.getString(index) else null
            } else {
                null
            }
        } ?: uri.lastPathSegment ?: "cookies.txt"
    }

    private fun showDownloadWarningDialog(context: Context) {
        AlertDialog.Builder(context)
            .setTitle("Download Warning")
            .setMessage("Some downloads may be corrupted in multi-thread downloading, if you experience some issues, switch back to single thread download!")
            .setPositiveButton("OK") { dialog, _ ->
                dialog.dismiss()
            }
            .show()
    }

    private fun navigateToProxies() {
        try {
            val activityFragmentContainer =
                activity?.findViewById<FragmentContainerView>(R.id.fragment_container_view)
            activityFragmentContainer?.let {
                val transaction = requireActivity().supportFragmentManager.beginTransaction()
                transaction.setCustomAnimations(
                    R.anim.surf_fragment_enter, R.anim.surf_fragment_exit,
                    R.anim.surf_fragment_pop_enter, R.anim.surf_fragment_pop_exit
                )
                transaction.add(it.id, ProxiesFragment.newInstance())
                transaction.addToBackStack("proxies")
                transaction.commit()
            }
        } catch (e: ClassCastException) {
            AppLogger.d("Can't get the fragment manager with this")
        }
    }

    private fun navigateToMigrationCenter() {
        try {
            val activityFragmentContainer =
                activity?.findViewById<FragmentContainerView>(R.id.fragment_container_view)
            activityFragmentContainer?.let {
                val transaction = requireActivity().supportFragmentManager.beginTransaction()
                transaction.setCustomAnimations(
                    R.anim.surf_fragment_enter, R.anim.surf_fragment_exit,
                    R.anim.surf_fragment_pop_enter, R.anim.surf_fragment_pop_exit
                )
                transaction.add(it.id, MigrationCenterFragment.newInstance())
                transaction.addToBackStack(MigrationCenterFragment.TAG)
                transaction.commit()
            }
        } catch (e: ClassCastException) {
            AppLogger.d("Can't get the fragment manager with this")
        }
    }
}
