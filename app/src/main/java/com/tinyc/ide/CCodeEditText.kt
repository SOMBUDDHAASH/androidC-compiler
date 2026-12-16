package com.tinyc.ide

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Parcelable
import android.text.Editable
import android.text.InputType
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatEditText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight native C code editor backed directly by AppCompatEditText.
 * Features a drawn line-number gutter, 4-space auto-indent on newline,
 * bounded 20-step ArrayDeque undo/redo, cursor nudging, and debounced
 * regex syntax highlighting with minimal memory overhead.
 */
class CCodeEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.editTextStyle
) : AppCompatEditText(context, attrs, defStyleAttr) {

    var onCodeModified: (() -> Unit)? = null
    var onHistoryStateChanged: ((canUndo: Boolean, canRedo: Boolean) -> Unit)? = null

    private class SyntaxSpan(color: Int) : ForegroundColorSpan(color)

    private data class SpanRange(val start: Int, val end: Int, val color: Int)

    private val density = resources.displayMetrics.density
    private val gutterRightGapPx = (10f * density).toInt()
    private val gutterLeftPadPx = (8f * density).toInt()
    private val textLeftGapPx = (10f * density).toInt()

    private val gutterBgPaint = Paint().apply {
        color = 0xFF101318.toInt()
    }
    private val gutterDividerPaint = Paint().apply {
        color = 0xFF2D333B.toInt()
        strokeWidth = max(1f, 1f * density)
    }
    private val gutterTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF6E7681.toInt()
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.RIGHT
    }

    private var gutterWidthPx = 0
    private var lastDigitCount = -1

    private var editorScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var highlightJob: Job? = null
    private var snapshotJob: Job? = null
    private var editGeneration = 0L
    private var isInternalEdit = false

    private var newlineInsertedAt = -1
    private var pendingBoundary = false

    private val undoStack = ArrayDeque<String>(MAX_HISTORY_STEPS)
    private val redoStack = ArrayDeque<String>(MAX_HISTORY_STEPS)
    private var committedSnapshot: String = ""

    init {
        typeface = Typeface.MONOSPACE
        setHorizontallyScrolling(true)
        inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS

        syncGutterMetrics()

        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (isInternalEdit || s == null) {
                    newlineInsertedAt = -1
                    pendingBoundary = false
                    return
                }
                newlineInsertedAt = if (count == 1 && start < s.length && s[start] == '\n') {
                    start
                } else {
                    -1
                }
                pendingBoundary = containsHistoryBoundary(s, start, count) || before > 1
            }

            override fun afterTextChanged(s: Editable?) {
                if (isInternalEdit || s == null) return

                val nlPos = newlineInsertedAt
                val hasBoundary = pendingBoundary
                newlineInsertedAt = -1
                pendingBoundary = false

                if (nlPos >= 0) {
                    applyAutoIndent(s, nlPos)
                }

                redoStack.clear()
                updateGutterWidthIfNeeded()
                onCodeModified?.invoke()
                notifyHistoryState()
                scheduleSyntaxHighlight()
                scheduleHistorySnapshot(hasBoundary)
            }
        })
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!editorScope.coroutineContext[Job]!!.isActive) {
            editorScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        }
    }

    override fun onDetachedFromWindow() {
        highlightJob?.cancel()
        snapshotJob?.cancel()
        editorScope.cancel()
        super.onDetachedFromWindow()
    }

    override fun onRestoreInstanceState(state: Parcelable?) {
        isInternalEdit = true
        try {
            super.onRestoreInstanceState(state)
        } finally {
            isInternalEdit = false
        }
        committedSnapshot = text?.toString() ?: ""
        undoStack.clear()
        redoStack.clear()
        notifyHistoryState()
        syncGutterMetrics()
        scheduleSyntaxHighlight(immediate = true)
    }

    override fun setTextSize(unit: Int, size: Float) {
        super.setTextSize(unit, size)
        syncGutterMetrics()
    }

    fun canUndo(): Boolean {
        val current = text?.toString() ?: ""
        return undoStack.isNotEmpty() || current != committedSnapshot
    }

    fun canRedo(): Boolean = redoStack.isNotEmpty()

    /** Replaces the editor buffer cleanly, resetting undo/redo history and highlighting. */
    fun setCodeText(content: String) {
        highlightJob?.cancel()
        snapshotJob?.cancel()
        editGeneration++
        undoStack.clear()
        redoStack.clear()
        committedSnapshot = content

        isInternalEdit = true
        try {
            setText(content)
            setSelection(0)
        } finally {
            isInternalEdit = false
        }
        updateGutterWidthIfNeeded()
        notifyHistoryState()
        scheduleSyntaxHighlight(immediate = true)
    }

    /** Inserts a symbol or indentation string at the current selection without stealing focus. */
    fun insertSymbol(symbol: String) {
        val editable = text ?: return
        val start = max(0, selectionStart)
        val end = max(0, selectionEnd)
        val lo = min(start, end)
        val hi = max(start, end)
        editable.replace(lo, hi, symbol)
        setSelection(lo + symbol.length)
    }

    /** Moves the cursor left (-1) or right (+1) by one character (or collapses selection). */
    fun nudgeCursor(delta: Int) {
        val editable = text ?: return
        val selStart = selectionStart
        val selEnd = selectionEnd
        val target = when {
            selStart < 0 -> 0
            selStart != selEnd -> if (delta < 0) min(selStart, selEnd) else max(selStart, selEnd)
            else -> (selStart + delta).coerceIn(0, editable.length)
        }
        setSelection(target)
    }

    fun undo() {
        snapshotJob?.cancel()
        val current = text?.toString() ?: return
        if (current != committedSnapshot) {
            pushBounded(undoStack, committedSnapshot)
            committedSnapshot = current
        }
        if (undoStack.isEmpty()) {
            notifyHistoryState()
            return
        }
        val target = undoStack.removeLast()
        pushBounded(redoStack, current)
        committedSnapshot = target
        applyHistoryText(current, target)
    }

    fun redo() {
        snapshotJob?.cancel()
        if (redoStack.isEmpty()) return
        val current = text?.toString() ?: return
        val target = redoStack.removeLast()
        pushBounded(undoStack, current)
        committedSnapshot = target
        applyHistoryText(current, target)
    }

    private fun applyHistoryText(previous: String, target: String) {
        highlightJob?.cancel()
        editGeneration++
        val cursorPos = computeRestoredCursor(previous, target)

        isInternalEdit = true
        try {
            val editable = text
            if (editable != null) {
                editable.replace(0, editable.length, target)
            } else {
                setText(target)
            }
            setSelection(cursorPos)
        } finally {
            isInternalEdit = false
        }

        updateGutterWidthIfNeeded()
        onCodeModified?.invoke()
        notifyHistoryState()
        scheduleSyntaxHighlight(immediate = true)
    }

    private fun computeRestoredCursor(previous: String, target: String): Int {
        val minLen = min(previous.length, target.length)
        var prefix = 0
        while (prefix < minLen && previous[prefix] == target[prefix]) {
            prefix++
        }
        var suffix = 0
        while (
            suffix < (minLen - prefix) &&
            previous[previous.length - 1 - suffix] == target[target.length - 1 - suffix]
        ) {
            suffix++
        }
        return (target.length - suffix).coerceIn(0, target.length)
    }

    private fun containsHistoryBoundary(s: CharSequence, start: Int, count: Int): Boolean {
        if (count <= 0) return false
        val end = min(s.length, start + count)
        for (i in start until end) {
            val ch = s[i]
            if (ch == ' ' || ch == '\n' || ch == '\t') return true
        }
        return false
    }

    private fun scheduleHistorySnapshot(hasBoundary: Boolean) {
        snapshotJob?.cancel()
        snapshotJob = editorScope.launch {
            delay(if (hasBoundary) SNAPSHOT_BOUNDARY_DEBOUNCE_MS else SNAPSHOT_IDLE_DEBOUNCE_MS)
            commitSnapshotIfChanged()
        }
    }

    private fun commitSnapshotIfChanged() {
        val current = text?.toString() ?: return
        if (current == committedSnapshot) return
        pushBounded(undoStack, committedSnapshot)
        committedSnapshot = current
        notifyHistoryState()
    }

    private fun pushBounded(stack: ArrayDeque<String>, snapshot: String) {
        if (stack.size >= MAX_HISTORY_STEPS) {
            stack.removeFirst()
        }
        stack.addLast(snapshot)
    }

    private fun notifyHistoryState() {
        onHistoryStateChanged?.invoke(canUndo(), canRedo())
    }

    private fun syncGutterMetrics() {
        @Suppress("SENSELESS_COMPARISON")
        if (gutterTextPaint == null) return
        gutterTextPaint.textSize = textSize
        lastDigitCount = -1
        updateGutterWidthIfNeeded()
        requestLayout()
        invalidate()
    }

    private fun updateGutterWidthIfNeeded() {
        @Suppress("SENSELESS_COMPARISON")
        if (gutterTextPaint == null) return
        val lines = max(1, lineCount)
        var digits = 1
        var n = lines
        while (n >= 10) {
            n /= 10
            digits++
        }
        val bucket = max(2, digits)
        if (bucket == lastDigitCount) return
        lastDigitCount = bucket

        val sample = "8".repeat(bucket)
        val textW = gutterTextPaint.measureText(sample).toInt()
        gutterWidthPx = gutterLeftPadPx + textW + gutterRightGapPx
        setPadding(gutterWidthPx + textLeftGapPx, paddingTop, paddingRight, paddingBottom)
    }

    private fun applyAutoIndent(editable: Editable, newlinePos: Int) {
        val prevLineStart = editable.lastIndexOf('\n', newlinePos - 1).let { idx ->
            if (idx < 0) 0 else idx + 1
        }
        var spaces = 0
        var i = prevLineStart
        while (i < newlinePos) {
            when (editable[i]) {
                ' ' -> spaces++
                '\t' -> spaces += 4
                else -> break
            }
            i++
        }

        // Add one extra 4-space indent level if the previous line opens a block with '{'
        var lastNonSpace = '\u0000'
        for (j in (newlinePos - 1) downTo prevLineStart) {
            val ch = editable[j]
            if (ch != ' ' && ch != '\t') {
                lastNonSpace = ch
                break
            }
        }
        if (lastNonSpace == '{') {
            spaces += 4
        }
        if (spaces <= 0) return

        val indent = " ".repeat(spaces)
        isInternalEdit = true
        try {
            editable.insert(newlinePos + 1, indent)
        } finally {
            isInternalEdit = false
        }
    }

    private fun scheduleSyntaxHighlight(immediate: Boolean = false) {
        val generation = ++editGeneration
        highlightJob?.cancel()
        highlightJob = editorScope.launch {
            if (!immediate) {
                delay(HIGHLIGHT_DEBOUNCE_MS)
            }
            val currentText = text ?: return@launch
            val snapshot = currentText.toString()
            if (snapshot.length > MAX_HIGHLIGHT_CHARS) return@launch

            val ranges = withContext(Dispatchers.Default) {
                computeHighlightRanges(snapshot)
            }

            if (generation != editGeneration) return@launch
            val editable = text ?: return@launch
            if (editable.length != snapshot.length || editable.toString() != snapshot) return@launch

            isInternalEdit = true
            try {
                val existing = editable.getSpans(0, editable.length, SyntaxSpan::class.java)
                for (span in existing) {
                    editable.removeSpan(span)
                }
                for (range in ranges) {
                    if (range.end <= editable.length) {
                        editable.setSpan(
                            SyntaxSpan(range.color),
                            range.start,
                            range.end,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                }
            } finally {
                isInternalEdit = false
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        updateGutterWidthIfNeeded()
        super.onDraw(canvas)

        val lyt = layout ?: return
        val sx = scrollX.toFloat()
        val sy = scrollY.toFloat()
        val gutterRight = sx + gutterWidthPx

        // Paint opaque gutter over horizontally scrolled text so code never bleeds into line numbers
        canvas.drawRect(sx, sy, gutterRight, sy + height, gutterBgPaint)
        canvas.drawLine(gutterRight, sy, gutterRight, sy + height, gutterDividerPaint)

        val totalPadTop = totalPaddingTop
        val firstLine = max(0, lyt.getLineForVertical(scrollY - totalPadTop))
        val lastLine = min(lyt.lineCount - 1, lyt.getLineForVertical(scrollY + height - totalPadTop))
        val textX = gutterRight - gutterRightGapPx

        for (line in firstLine..lastLine) {
            val baseline = (totalPadTop + lyt.getLineBaseline(line)).toFloat()
            canvas.drawText((line + 1).toString(), textX, baseline, gutterTextPaint)
        }
    }

    companion object {
        private const val MAX_HISTORY_STEPS = 20
        private const val SNAPSHOT_BOUNDARY_DEBOUNCE_MS = 250L
        private const val SNAPSHOT_IDLE_DEBOUNCE_MS = 800L
        private const val HIGHLIGHT_DEBOUNCE_MS = 250L
        private const val MAX_HIGHLIGHT_CHARS = 128 * 1024

        private const val COLOR_COMMENT = 0xFF8B949E.toInt()
        private const val COLOR_STRING = 0xFFA5D6FF.toInt()
        private const val COLOR_PREPROC = 0xFFD2A8FF.toInt()
        private const val COLOR_KEYWORD = 0xFFFF7B72.toInt()
        private const val COLOR_TYPE = 0xFF79C0FF.toInt()
        private const val COLOR_NUMBER = 0xFFF2CC60.toInt()

        // Single-pass ordered regex ensures comments/strings mask inner keywords and numbers.
        private val TOKEN_REGEX = Regex(
            pattern = """(/\*[\s\S]*?\*/|//[^\n]*)|("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')|(^[ \t]*#[^\n]*)|\b(auto|break|case|const|continue|default|do|else|enum|extern|for|goto|if|inline|register|restrict|return|sizeof|static|struct|switch|typedef|union|volatile|while)\b|\b(bool|char|double|float|int|long|short|signed|unsigned|void|_Bool|_Complex|_Imaginary|size_t|ssize_t|int8_t|uint8_t|int16_t|uint16_t|int32_t|uint32_t|int64_t|uint64_t|FILE|NULL|true|false)\b|\b(0[xX][0-9a-fA-F]+[uUlL]*|0[bB][01]+[uUlL]*|\d+(?:\.\d+)?(?:[eE][+-]?\d+)?[fFuUlL]*)\b""",
            option = RegexOption.MULTILINE
        )

        private fun computeHighlightRanges(source: String): List<SpanRange> {
            val result = ArrayList<SpanRange>(128)
            for (match in TOKEN_REGEX.findAll(source)) {
                val color = when {
                    match.groups[1] != null -> COLOR_COMMENT
                    match.groups[2] != null -> COLOR_STRING
                    match.groups[3] != null -> COLOR_PREPROC
                    match.groups[4] != null -> COLOR_KEYWORD
                    match.groups[5] != null -> COLOR_TYPE
                    match.groups[6] != null -> COLOR_NUMBER
                    else -> continue
                }
                result.add(SpanRange(match.range.first, match.range.last + 1, color))
            }
            return result
        }
    }
}
