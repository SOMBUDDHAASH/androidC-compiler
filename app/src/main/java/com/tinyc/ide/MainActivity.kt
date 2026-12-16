package com.tinyc.ide

import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import com.tinyc.ide.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.max

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var runner: TccRunner
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var activeUri: Uri? = null
    private var currentFileName: String = DEFAULT_FILENAME
    private var isDirty: Boolean = false
    private var isConsoleVisible: Boolean = true
    private var isSysrootReady: Boolean = false
    private var editorFontSizeSp: Float = FONT_SIZE_DEFAULT_SP
    private var runJob: Job? = null

    private val openDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                loadFromUri(uri)
            }
        }

    private val saveAsLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/x-csrc")) { uri ->
            if (uri != null) {
                saveToUri(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        runner = TccRunner(applicationContext)

        setupToolbar()
        setupQuickSymbolBar()
        setupConsoleInput()
        setupEditorListener()

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedSize = prefs.getFloat(KEY_FONT_SIZE_SP, FONT_SIZE_DEFAULT_SP)
        applyEditorFontSize(savedSize, persist = false)

        if (savedInstanceState != null) {
            currentFileName = savedInstanceState.getString(KEY_FILENAME, DEFAULT_FILENAME)
            val uriStr = savedInstanceState.getString(KEY_URI)
            activeUri = if (uriStr != null) Uri.parse(uriStr) else null
            isDirty = savedInstanceState.getBoolean(KEY_DIRTY, false)
            isConsoleVisible = savedInstanceState.getBoolean(KEY_CONSOLE_VISIBLE, true)
            binding.tvConsole.text = savedInstanceState.getString(KEY_CONSOLE, "")
            updateFilenameHeader()
        } else {
            currentFileName = DEFAULT_FILENAME
            activeUri = null
            isDirty = false
            isConsoleVisible = true
            binding.codeEditor.setCodeText(HELLO_WORLD_C)
            updateFilenameHeader()
        }

        setConsoleVisible(isConsoleVisible)
        applyResponsiveLayout(resources.configuration.screenWidthDp)
        updateHistoryButtons(binding.codeEditor.canUndo(), binding.codeEditor.canRedo())
        prepareSysroot()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyResponsiveLayout(newConfig.screenWidthDp)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_FILENAME, currentFileName)
        outState.putString(KEY_URI, activeUri?.toString())
        outState.putBoolean(KEY_DIRTY, isDirty)
        outState.putBoolean(KEY_CONSOLE_VISIBLE, isConsoleVisible)
        outState.putString(KEY_CONSOLE, binding.tvConsole.text?.toString() ?: "")
    }

    override fun onDestroy() {
        runner.stop()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun prepareSysroot() {
        setRunButtonPreparing()
        uiScope.launch {
            val result = runner.ensureSysroot()
            result.onSuccess {
                isSysrootReady = true
                updateRunButtonState(running = runner.isRunning)
            }.onFailure { err ->
                isSysrootReady = false
                binding.btnRun.isEnabled = false
                binding.btnRun.text = getString(R.string.btn_run)
                setConsoleText("Sysroot extraction failed: ${err.message}\n")
            }
        }
    }

    private fun setupToolbar() {
        binding.btnUndo.setOnClickListener {
            binding.codeEditor.undo()
        }

        binding.btnRedo.setOnClickListener {
            binding.codeEditor.redo()
        }

        binding.btnFontDown.setOnClickListener {
            applyEditorFontSize(editorFontSizeSp - FONT_SIZE_STEP_SP, persist = true)
        }

        binding.btnFontUp.setOnClickListener {
            applyEditorFontSize(editorFontSizeSp + FONT_SIZE_STEP_SP, persist = true)
        }

        binding.btnConsole.setOnClickListener {
            setConsoleVisible(!isConsoleVisible)
        }

        binding.btnNew.setOnClickListener {
            confirmDiscardIfDirty {
                activeUri = null
                currentFileName = UNTITLED_FILENAME
                isDirty = false
                binding.codeEditor.setCodeText(NEW_FILE_TEMPLATE)
                updateFilenameHeader()
            }
        }

        binding.btnOpen.setOnClickListener {
            confirmDiscardIfDirty {
                openDocumentLauncher.launch(arrayOf("*/*"))
            }
        }

        binding.btnSave.setOnClickListener {
            val uri = activeUri
            if (uri != null) {
                saveToUri(uri)
            } else {
                saveAsLauncher.launch(currentFileName)
            }
        }

        binding.btnSaveAs.setOnClickListener {
            saveAsLauncher.launch(currentFileName)
        }

        binding.btnRun.setOnClickListener {
            if (!isSysrootReady) return@setOnClickListener
            if (runner.isRunning) {
                runner.stop()
            } else {
                if (!isConsoleVisible) {
                    setConsoleVisible(true)
                }
                startExecution()
            }
        }
    }

    private fun setupQuickSymbolBar() {
        val bar = binding.symbolBar
        for (i in 0 until bar.childCount) {
            val child = bar.getChildAt(i)
            if (child is Button) {
                child.setOnClickListener {
                    val tag = child.tag as? String ?: return@setOnClickListener
                    if (!binding.codeEditor.hasFocus()) {
                        binding.codeEditor.requestFocus()
                    }
                    when (tag) {
                        TAG_NUDGE_LEFT -> binding.codeEditor.nudgeCursor(-1)
                        TAG_NUDGE_RIGHT -> binding.codeEditor.nudgeCursor(1)
                        else -> binding.codeEditor.insertSymbol(tag)
                    }
                }
            }
        }
    }

    private fun setupConsoleInput() {
        binding.btnSend.setOnClickListener { sendStdinInput() }
        binding.etStdin.setOnEditorActionListener { _, actionId, event ->
            val isSendAction = actionId == EditorInfo.IME_ACTION_SEND ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isSendAction) {
                sendStdinInput()
                true
            } else {
                false
            }
        }
    }

    private fun setupEditorListener() {
        binding.codeEditor.onCodeModified = {
            if (!isDirty) {
                isDirty = true
                updateFilenameHeader()
            }
        }
        binding.codeEditor.onHistoryStateChanged = { canUndo, canRedo ->
            updateHistoryButtons(canUndo, canRedo)
        }
    }

    private fun applyResponsiveLayout(screenWidthDp: Int) {
        val isWide = screenWidthDp >= WIDE_LAYOUT_MIN_DP
        binding.workspace.orientation = if (isWide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL

        val dividerPx = max(1, (1f * resources.displayMetrics.density).toInt())

        val editorLp = binding.editorPane.layoutParams as LinearLayout.LayoutParams
        val dividerLp = binding.workspaceDivider.layoutParams as LinearLayout.LayoutParams
        val consoleLp = binding.consolePane.layoutParams as LinearLayout.LayoutParams

        if (isWide) {
            editorLp.width = 0
            editorLp.height = LinearLayout.LayoutParams.MATCH_PARENT
            editorLp.weight = 0.65f

            dividerLp.width = dividerPx
            dividerLp.height = LinearLayout.LayoutParams.MATCH_PARENT

            consoleLp.width = 0
            consoleLp.height = LinearLayout.LayoutParams.MATCH_PARENT
            consoleLp.weight = 0.35f
        } else {
            editorLp.width = LinearLayout.LayoutParams.MATCH_PARENT
            editorLp.height = 0
            editorLp.weight = 0.60f

            dividerLp.width = LinearLayout.LayoutParams.MATCH_PARENT
            dividerLp.height = dividerPx

            consoleLp.width = LinearLayout.LayoutParams.MATCH_PARENT
            consoleLp.height = 0
            consoleLp.weight = 0.40f
        }

        binding.editorPane.layoutParams = editorLp
        binding.workspaceDivider.layoutParams = dividerLp
        binding.consolePane.layoutParams = consoleLp
    }

    private fun setConsoleVisible(visible: Boolean) {
        isConsoleVisible = visible
        val vis = if (visible) View.VISIBLE else View.GONE
        binding.consolePane.visibility = vis
        binding.workspaceDivider.visibility = vis
        binding.btnConsole.setBackgroundResource(
            if (visible) R.drawable.bg_toolbar_btn_active else R.drawable.bg_toolbar_btn
        )
    }

    private fun applyEditorFontSize(sizeSp: Float, persist: Boolean) {
        val clamped = sizeSp.coerceIn(FONT_SIZE_MIN_SP, FONT_SIZE_MAX_SP)
        editorFontSizeSp = clamped
        binding.codeEditor.setTextSize(TypedValue.COMPLEX_UNIT_SP, clamped)

        val canDecrease = clamped > FONT_SIZE_MIN_SP
        val canIncrease = clamped < FONT_SIZE_MAX_SP
        binding.btnFontDown.isEnabled = canDecrease
        binding.btnFontDown.alpha = if (canDecrease) 1.0f else 0.4f
        binding.btnFontUp.isEnabled = canIncrease
        binding.btnFontUp.alpha = if (canIncrease) 1.0f else 0.4f

        if (persist) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putFloat(KEY_FONT_SIZE_SP, clamped)
                .apply()
        }
    }

    private fun updateHistoryButtons(canUndo: Boolean, canRedo: Boolean) {
        binding.btnUndo.isEnabled = canUndo
        binding.btnUndo.alpha = if (canUndo) 1.0f else 0.4f
        binding.btnRedo.isEnabled = canRedo
        binding.btnRedo.alpha = if (canRedo) 1.0f else 0.4f
    }

    private fun startExecution() {
        val code = binding.codeEditor.text?.toString() ?: ""
        setConsoleText("")
        updateRunButtonState(running = true)

        runJob?.cancel()
        runJob = uiScope.launch {
            try {
                runner.execute(code, uiScope) { snapshot ->
                    setConsoleText(snapshot)
                }
            } finally {
                updateRunButtonState(running = false)
            }
        }
    }

    private fun sendStdinInput() {
        if (!runner.isRunning) return
        val input = binding.etStdin.text?.toString() ?: ""
        binding.etStdin.setText("")
        uiScope.launch {
            runner.sendStdin(input, uiScope) { snapshot ->
                setConsoleText(snapshot)
            }
        }
    }

    private fun setConsoleText(text: String) {
        binding.tvConsole.text = text
        binding.consoleScroll.post {
            binding.consoleScroll.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun setRunButtonPreparing() {
        binding.btnRun.isEnabled = false
        binding.btnRun.text = getString(R.string.btn_preparing)
        binding.btnRun.setBackgroundResource(R.drawable.bg_run_btn)
        binding.btnSend.isEnabled = false
    }

    private fun updateRunButtonState(running: Boolean) {
        if (!isSysrootReady) {
            setRunButtonPreparing()
            return
        }
        binding.btnRun.isEnabled = true
        binding.btnSend.isEnabled = running
        if (running) {
            binding.btnRun.text = getString(R.string.btn_stop)
            binding.btnRun.setBackgroundResource(R.drawable.bg_stop_btn)
        } else {
            binding.btnRun.text = getString(R.string.btn_run)
            binding.btnRun.setBackgroundResource(R.drawable.bg_run_btn)
        }
    }

    private fun updateFilenameHeader() {
        binding.tvFilename.text = if (isDirty) "$currentFileName *" else currentFileName
    }

    private fun confirmDiscardIfDirty(onProceed: () -> Unit) {
        if (!isDirty) {
            onProceed()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Unsaved Changes")
            .setMessage("Discard unsaved changes to $currentFileName?")
            .setPositiveButton("Discard") { _, _ -> onProceed() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun loadFromUri(uri: Uri) {
        uiScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val content = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                        it.readText()
                    } ?: throw IOException("Unable to read selected file")
                    val name = DocumentFile.fromSingleUri(this@MainActivity, uri)?.name ?: DEFAULT_FILENAME
                    content to name
                }
            }
            result.onSuccess { (content, name) ->
                activeUri = uri
                currentFileName = name
                isDirty = false
                binding.codeEditor.setCodeText(content)
                updateFilenameHeader()
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, "Open failed: ${err.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveToUri(uri: Uri) {
        val content = binding.codeEditor.text?.toString() ?: ""
        uiScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = try {
                        contentResolver.openOutputStream(uri, "wt")
                    } catch (_: Exception) {
                        contentResolver.openOutputStream(uri, "w")
                    } ?: throw IOException("Unable to open file for writing")

                    stream.bufferedWriter(Charsets.UTF_8).use { writer ->
                        writer.write(content)
                    }
                    DocumentFile.fromSingleUri(this@MainActivity, uri)?.name ?: currentFileName
                }
            }
            result.onSuccess { name ->
                activeUri = uri
                currentFileName = name
                isDirty = false
                updateFilenameHeader()
                Toast.makeText(this@MainActivity, "Saved $name", Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, "Save failed: ${err.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "tinyc_ide_prefs"
        private const val KEY_FONT_SIZE_SP = "editor_text_size_sp"
        private const val FONT_SIZE_MIN_SP = 11f
        private const val FONT_SIZE_MAX_SP = 22f
        private const val FONT_SIZE_DEFAULT_SP = 14f
        private const val FONT_SIZE_STEP_SP = 1f
        private const val WIDE_LAYOUT_MIN_DP = 600

        private const val TAG_NUDGE_LEFT = "__NUDGE_LEFT__"
        private const val TAG_NUDGE_RIGHT = "__NUDGE_RIGHT__"

        private const val DEFAULT_FILENAME = "main.c"
        private const val UNTITLED_FILENAME = "untitled.c"
        private const val KEY_FILENAME = "state_filename"
        private const val KEY_URI = "state_uri"
        private const val KEY_DIRTY = "state_dirty"
        private const val KEY_CONSOLE_VISIBLE = "state_console_visible"
        private const val KEY_CONSOLE = "state_console"

        private val HELLO_WORLD_C = """
            #include <stdio.h>

            int main(void) {
                printf("Hello, World!\n");
                return 0;
            }
        """.trimIndent() + "\n"

        private val NEW_FILE_TEMPLATE = """
            #include <stdio.h>

            int main(void) {
                
                return 0;
            }
        """.trimIndent() + "\n"
    }
}
