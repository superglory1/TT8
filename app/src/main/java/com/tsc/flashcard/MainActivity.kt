package com.tsc.flashcard

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.Editable
import android.text.TextPaint
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.view.ActionMode
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.tsc.flashcard.data.CardRepository
import com.tsc.flashcard.data.FlashCard
import com.tsc.flashcard.databinding.ActivityMainBinding
import com.tsc.flashcard.util.ChineseTokenizer
import com.tsc.flashcard.util.XlsxHelper
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: CardRepository
    private lateinit var tokenizer: ChineseTokenizer
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var allCards = mutableListOf<FlashCard>()
    private var filteredCards = mutableListOf<FlashCard>()
    private var currentIndex = 0
    private var isAnswerVisible = false
    private var isAnswerSelectMode = false
    private var isQuestionMinimized = false

    companion object {
        private const val MENU_ID_GEMINI_SEARCH = 1001
        private const val MENU_ID_DECK_SEARCH = 1002
        private const val MENU_ID_TTS_SELECTION = 1003
    }

    // Persistent filter & shuffle state
    private val selectedParts = mutableSetOf<Int>()
    private val selectedLevels = mutableSetOf<Int>()
    private var shuffleEnabled = false
    private var shuffledOrder = mutableListOf<String>()

    // Tapped word history for current card
    private val cardClickedWords = LinkedHashSet<String>()
    private var highlightedWord: String = ""

    // Preferences
    private val prefs by lazy { getSharedPreferences("tsc_prefs", Context.MODE_PRIVATE) }
    private var fontSizeSp = 19f
    private var lineSpacingMult = 1.3f
    private var fontFamilyIdx = 0 // 0=Sans, 1=Serif, 2=Mono
    private var fontBold = false
    private var ttsRate = 0.9f
    private var pendingImportReplace = true

    private val importXlsxLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) importExcelFromUri(uri, replace = pendingImportReplace)
    }

    private val exportXlsxLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
    ) { uri: Uri? ->
        if (uri != null) exportExcelToUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = CardRepository(this)
        tokenizer = ChineseTokenizer(this)
        tts = TextToSpeech(this, this)

        loadSettings()
        allCards = repository.loadCards()
        applyPaneWeightsFromPrefs()
        setupDragDividers()
        setupListeners()
        updateAnswerSelectModeUi()
        applyFontSettings()

        val savedCardId = prefs.getString("last_card_id", null)
        applyFilters(resetIndex = true, preferredCardId = savedCardId)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = tts?.setLanguage(Locale.SIMPLIFIED_CHINESE)
            ttsReady = (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED)
            tts?.setSpeechRate(ttsRate)
        }
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    private fun loadSettings() {
        fontSizeSp = prefs.getFloat("font_size", 19f)
        lineSpacingMult = prefs.getFloat("line_spacing", 1.3f)
        fontFamilyIdx = prefs.getInt("font_family", 0)
        fontBold = prefs.getBoolean("font_bold", false)
        ttsRate = prefs.getFloat("tts_rate", 0.9f)
        isAnswerSelectMode = prefs.getBoolean("answer_select_mode", false)
        isQuestionMinimized = prefs.getBoolean("question_minimized", false)

        // Restore saved filters & shuffle order
        selectedParts.clear()
        prefs.getString("filter_parts", "")
            ?.split(",")
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.let { selectedParts.addAll(it) }

        selectedLevels.clear()
        prefs.getString("filter_levels", "")
            ?.split(",")
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.let { selectedLevels.addAll(it) }

        shuffleEnabled = prefs.getBoolean("filter_shuffle", false)

        shuffledOrder.clear()
        prefs.getString("shuffled_order", "")
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.let { shuffledOrder.addAll(it) }
    }

    private fun saveFilterSettings() {
        prefs.edit()
            .putString("filter_parts", selectedParts.sorted().joinToString(","))
            .putString("filter_levels", selectedLevels.sorted().joinToString(","))
            .putBoolean("filter_shuffle", shuffleEnabled)
            .putString("shuffled_order", shuffledOrder.joinToString(","))
            .apply()
    }

    private fun saveLastCardId() {
        val id = currentCard()?.id ?: ""
        prefs.edit().putString("last_card_id", id).apply()
    }

    private fun performReshuffle(showToast: Boolean = true) {
        shuffledOrder = allCards.map { it.id }.shuffled().toMutableList()
        shuffleEnabled = true
        saveFilterSettings()
        applyFilters(resetIndex = true)
        if (showToast) {
            Toast.makeText(this, "문제 순서를 새로 랜덤하게 섞었습니다!", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupListeners() {
        // Level Up / Down
        binding.btnLevelUp.setOnClickListener { changeCurrentLevel(+1) }
        binding.btnLevelDown.setOnClickListener { changeCurrentLevel(-1) }
        binding.tvLevelBadge.setOnClickListener { showQuickLevelDialog() }

        // Top controls
        binding.btnSearch.setOnClickListener {
            showSearchDialog(binding.etSelectedWord.text.toString().trim())
        }
        binding.btnFilter.setOnClickListener { showFilterDialog() }
        binding.btnFont.setOnClickListener { showFontDialog() }
        binding.btnMenu.setOnClickListener { showMainMenuDialog() }

        // Answer tap-to-reveal & range selection toggle (Pane 3)
        binding.answerMask.setOnClickListener { revealAnswer() }
        binding.part7ImageContainer.setOnClickListener { revealAnswer() }
        binding.ivPart7Question.setOnClickListener { revealAnswer() }
        binding.tvPart7BackToImage.setOnClickListener { hideAnswer() }
        binding.btnToggleAnswer.setOnClickListener {
            if (isAnswerVisible) hideAnswer() else revealAnswer()
        }
        binding.btnSelectRange.setOnClickListener {
            isAnswerSelectMode = !isAnswerSelectMode
            prefs.edit().putBoolean("answer_select_mode", isAnswerSelectMode).apply()
            if (isAnswerSelectMode && !isAnswerVisible && currentCard() != null) {
                revealAnswer()
            }
            updateAnswerSelectModeUi()
            currentCard()?.let { renderAnswerText(it.activeAnswer()) }
            val msg = if (isAnswerSelectMode) {
                "범위 선택 모드: 답안을 길게 눌러 구간을 드래그한 뒤 [🔊 선택 듣기] 또는 [✨ 제미나이 검색]을 누르세요."
            } else {
                "단어 터치 모드로 전환되었습니다."
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
        binding.btnAnswerA.setOnClickListener { selectAnswerVariant("A") }
        binding.btnAnswerB.setOnClickListener { selectAnswerVariant("B") }

        // Minimize / expand Question pane (frees space for Answer pane)
        binding.btnMinimizeQuestion.setOnClickListener {
            isQuestionMinimized = !isQuestionMinimized
            prefs.edit().putBoolean("question_minimized", isQuestionMinimized).apply()
            applyPaneWeightsFromPrefs()
        }

        // Copy full question & TTS buttons
        binding.btnCopyQuestion.setOnClickListener {
            val card = currentCard()
            if (card == null) {
                Toast.makeText(this, "복사할 문제가 없습니다.", Toast.LENGTH_SHORT).show()
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("TSC Question", card.question))
                Toast.makeText(this, "문제 전체가 복사되었습니다.", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnTtsQuestion.setOnClickListener {
            currentCard()?.let { speakChinese(it.question) }
        }
        binding.btnTtsAnswer.setOnClickListener {
            val selectedFromAnswer = if (isAnswerSelectMode) getSelectedAnswerText() else ""
            if (selectedFromAnswer.isNotEmpty()) {
                speakChinese(selectedFromAnswer)
            } else {
                currentCard()?.let { speakChinese(it.activeAnswer()) }
            }
        }

        // Pane 4: In-deck word search, Gemini word search, Full answer search, Prev / Next
        binding.btnSearchInDeck.setOnClickListener {
            val selectedFromAnswer = if (isAnswerSelectMode) getSelectedAnswerText() else ""
            val query = selectedFromAnswer.ifEmpty { binding.etSelectedWord.text.toString().trim() }
            showSearchDialog(query)
        }
        binding.btnGeminiWord.setOnClickListener {
            val selectedFromAnswer = if (isAnswerSelectMode) getSelectedAnswerText() else ""
            val word = selectedFromAnswer.ifEmpty { binding.etSelectedWord.text.toString().trim() }
            if (word.isEmpty()) {
                Toast.makeText(this, "먼저 문제나 답안에서 단어나 구간을 선택하거나 입력하세요.", Toast.LENGTH_SHORT).show()
            } else {
                if (selectedFromAnswer.isNotEmpty()) {
                    binding.etSelectedWord.setText(selectedFromAnswer)
                    binding.etSelectedWord.setSelection(selectedFromAnswer.length)
                    cardClickedWords.add(selectedFromAnswer)
                    rebuildWordChips()
                }
                launchGeminiSearch("$word 병음 뜻 예문")
            }
        }
        binding.btnGeminiFull.setOnClickListener {
            val card = currentCard()
            if (card == null) {
                Toast.makeText(this, "표시할 답안이 없습니다.", Toast.LENGTH_SHORT).show()
            } else {
                launchGeminiSearch("${card.activeAnswer()} 병음 뜻 예문")
            }
        }
        binding.btnPrev.setOnClickListener { moveCard(-1) }
        binding.btnNext.setOnClickListener { moveCard(+1) }
    }

    private fun currentCard(): FlashCard? {
        return filteredCards.getOrNull(currentIndex)
    }

    private fun moveCard(delta: Int) {
        if (filteredCards.isEmpty()) return
        tts?.stop()
        currentIndex = (currentIndex + delta + filteredCards.size) % filteredCards.size
        saveLastCardId()
        renderCurrentCard()
    }

    private fun changeCurrentLevel(delta: Int) {
        val card = currentCard() ?: return
        val newLevel = (card.level + delta).coerceIn(1, 4)
        if (newLevel != card.level) {
            card.level = newLevel
            repository.saveCards(allCards)
            updateLevelBadge(card.level)
            Toast.makeText(this, "레벨이 ${card.levelLabel()}(으)로 변경되었습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showQuickLevelDialog() {
        val card = currentCard() ?: return
        val levels = arrayOf("L1 (처음/미암기)", "L2 (조금 암기)", "L3 (대부분 암기)", "L4 (완벽 암기)")
        AlertDialog.Builder(this)
            .setTitle("레벨 직접 선택 (현재: ${card.levelLabel()})")
            .setSingleChoiceItems(levels, card.level - 1) { dialog, which ->
                card.level = which + 1
                repository.saveCards(allCards)
                updateLevelBadge(card.level)
                dialog.dismiss()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun updateLevelBadge(level: Int) {
        binding.tvLevelBadge.text = "L$level"
        val colorRes = when (level) {
            1 -> R.color.level_l1
            2 -> R.color.level_l2
            3 -> R.color.level_l3
            else -> R.color.level_l4
        }
        val bg = binding.tvLevelBadge.background as? GradientDrawable
        bg?.setColor(ContextCompat.getColor(this, colorRes))
    }

    private fun renderCurrentCard() {
        cardClickedWords.clear()
        highlightedWord = ""
        binding.etSelectedWord.setText("")
        rebuildWordChips()

        val card = currentCard()
        if (card == null) {
            binding.tvPartInfo.text = "조건에 맞는 문제 없음"
            binding.tvProgress.text = "0 / 0"
            updateLevelBadge(1)
            binding.tvQuestion.text = "필터 조건에 해당하는 문항이 없습니다. 상단 [필터]에서 Part나 Level을 다시 선택해 주세요."
            binding.tvAnswer.text = ""
            updateAnswerABButtons(null)
            hideAnswer()
            return
        }

        binding.tvPartInfo.text = "Part ${card.part} · No. ${card.no}"
        binding.tvProgress.text = "${currentIndex + 1} / ${filteredCards.size}"
        updateLevelBadge(card.level)
        applyPaneWeightsFromPrefs()

        updateAnswerABButtons(card)
        if (isUnifiedPart7(card)) {
            bindPart7Image(card)
        } else {
            binding.ivPart7Question.setImageDrawable(null)
            setClickableChineseText(binding.tvQuestion, card.question)
        }
        renderAnswerText(card.activeAnswer())

        // Always start with question/picture visible until tapped once
        hideAnswer()
    }

    private fun isUnifiedPart7(card: FlashCard?): Boolean {
        return card != null && (card.part == 7 || card.hasImage())
    }

    private fun bindPart7Image(card: FlashCard) {
        if (card.hasImage()) {
            val file = repository.getImageFile(card.imageFile)
            if (file.exists()) {
                val opts = BitmapFactory.Options().apply { inPreferredConfig = android.graphics.Bitmap.Config.RGB_565 }
                val bmp = BitmapFactory.decodeFile(file.absolutePath, opts)
                if (bmp != null) {
                    binding.ivPart7Question.setImageBitmap(bmp)
                    binding.tvPart7ImageHint.text = "👆 그림을 터치하면 모범 답안이 보입니다"
                    return
                }
            }
        }
        binding.ivPart7Question.setImageDrawable(null)
        binding.tvPart7ImageHint.text = "그림이 없는 7부분 문항입니다 (터치하여 답안 보기)"
    }

    private fun revealAnswer() {
        isAnswerVisible = true
        val unified = isUnifiedPart7(currentCard())
        binding.answerMask.visibility = View.GONE
        binding.part7ImageContainer.visibility = View.GONE
        binding.answerScrollWrapper.visibility = View.VISIBLE
        binding.tvPart7BackToImage.visibility = if (unified) View.VISIBLE else View.GONE
        binding.btnToggleAnswer.text = if (unified) "🖼️ 그림" else "숨기기"
    }

    private fun hideAnswer() {
        isAnswerVisible = false
        val unified = isUnifiedPart7(currentCard())
        binding.answerScrollWrapper.visibility = View.GONE
        binding.tvPart7BackToImage.visibility = View.GONE
        if (unified) {
            binding.answerMask.visibility = View.GONE
            binding.part7ImageContainer.visibility = View.VISIBLE
            binding.btnToggleAnswer.text = "답안보기"
        } else {
            binding.part7ImageContainer.visibility = View.GONE
            binding.answerMask.visibility = View.VISIBLE
            binding.btnToggleAnswer.text = "보기"
        }
    }

    private val answerSelectionCallback = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.add(Menu.NONE, MENU_ID_TTS_SELECTION, 0, "🔊 선택 듣기")
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(Menu.NONE, MENU_ID_GEMINI_SEARCH, 1, "✨ 제미나이 검색")
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(Menu.NONE, MENU_ID_DECK_SEARCH, 2, "🔍 단어장 검색")
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            val selected = getSelectedAnswerText()
            return when (item.itemId) {
                MENU_ID_TTS_SELECTION -> {
                    if (selected.isNotEmpty()) {
                        speakChinese(selected)
                    } else {
                        Toast.makeText(this@MainActivity, "들을 구간을 먼저 드래그해 선택해 주세요.", Toast.LENGTH_SHORT).show()
                    }
                    true
                }
                MENU_ID_GEMINI_SEARCH -> {
                    if (selected.isNotEmpty()) {
                        binding.etSelectedWord.setText(selected)
                        binding.etSelectedWord.setSelection(selected.length)
                        cardClickedWords.add(selected)
                        rebuildWordChips()
                        launchGeminiSearch("$selected 병음 뜻 예문")
                    } else {
                        Toast.makeText(this@MainActivity, "검색할 구간을 먼저 드래그해 선택해 주세요.", Toast.LENGTH_SHORT).show()
                    }
                    mode.finish()
                    true
                }
                MENU_ID_DECK_SEARCH -> {
                    if (selected.isNotEmpty()) {
                        binding.etSelectedWord.setText(selected)
                        binding.etSelectedWord.setSelection(selected.length)
                        showSearchDialog(selected)
                    }
                    mode.finish()
                    true
                }
                else -> false
            }
        }

        override fun onDestroyActionMode(mode: ActionMode) {}
    }

    private fun getSelectedAnswerText(): String {
        val text = binding.tvAnswer.text ?: return ""
        val start = binding.tvAnswer.selectionStart
        val end = binding.tvAnswer.selectionEnd
        if (start < 0 || end < 0 || start == end) return ""
        val min = minOf(start, end).coerceIn(0, text.length)
        val max = maxOf(start, end).coerceIn(0, text.length)
        return text.subSequence(min, max).toString().trim()
    }

    private fun selectAnswerVariant(variant: String) {
        val card = currentCard() ?: return
        if (variant == "B" && !card.hasAnswerB()) {
            Toast.makeText(this, "이 문항에는 답안(B)가 등록되어 있지 않습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        if (card.selectedAnswer != variant) {
            card.selectedAnswer = variant
            repository.saveCards(allCards)
            tts?.stop()
            updateAnswerABButtons(card)
            renderAnswerText(card.activeAnswer())
            Toast.makeText(this, "답안($variant)을 선택했습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateAnswerABButtons(card: FlashCard?) {
        val activeBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
        val inactiveBg = ColorStateList.valueOf(Color.parseColor("#F1F5F9"))
        val activeText = Color.WHITE
        val inactiveText = ContextCompat.getColor(this, R.color.text_secondary)

        if (card == null) {
            binding.btnAnswerA.backgroundTintList = inactiveBg
            binding.btnAnswerA.setTextColor(inactiveText)
            binding.btnAnswerB.backgroundTintList = inactiveBg
            binding.btnAnswerB.setTextColor(inactiveText)
            binding.btnAnswerB.alpha = 0.4f
            return
        }

        val isB = (card.selectedAnswer == "B" && card.hasAnswerB())
        binding.btnAnswerA.backgroundTintList = if (!isB) activeBg else inactiveBg
        binding.btnAnswerA.setTextColor(if (!isB) activeText else inactiveText)

        binding.btnAnswerB.backgroundTintList = if (isB) activeBg else inactiveBg
        binding.btnAnswerB.setTextColor(if (isB) activeText else inactiveText)
        binding.btnAnswerB.alpha = if (card.hasAnswerB()) 1.0f else 0.35f
    }

    private fun updateAnswerSelectModeUi() {
        if (isAnswerSelectMode) {
            binding.btnSelectRange.text = "✅ 선택중"
            binding.btnSelectRange.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.gemini_btn))
            binding.btnSelectRange.setTextColor(Color.WHITE)
        } else {
            binding.btnSelectRange.text = "✂️ 선택"
            binding.btnSelectRange.backgroundTintList =
                ColorStateList.valueOf(Color.TRANSPARENT)
            binding.btnSelectRange.setTextColor(ContextCompat.getColor(this, R.color.primary))
        }
    }

    private fun renderAnswerText(answer: String) {
        if (isAnswerSelectMode) {
            binding.tvAnswer.customSelectionActionModeCallback = answerSelectionCallback
            binding.tvAnswer.setTextIsSelectable(true)
            binding.tvAnswer.highlightColor = Color.parseColor("#BFDBFE")
            if (highlightedWord.isNotEmpty() && answer.contains(highlightedWord, ignoreCase = true)) {
                val ssb = SpannableStringBuilder(answer)
                val highlightColor = ContextCompat.getColor(this, R.color.highlight_word)
                var idx = answer.indexOf(highlightedWord, ignoreCase = true)
                while (idx >= 0) {
                    ssb.setSpan(
                        BackgroundColorSpan(highlightColor),
                        idx,
                        idx + highlightedWord.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    idx = answer.indexOf(highlightedWord, idx + highlightedWord.length, ignoreCase = true)
                }
                binding.tvAnswer.text = ssb
            } else {
                binding.tvAnswer.text = answer
            }
        } else {
            binding.tvAnswer.customSelectionActionModeCallback = null
            binding.tvAnswer.setTextIsSelectable(false)
            setClickableChineseText(binding.tvAnswer, answer)
        }
    }

    private fun setClickableChineseText(tv: TextView, text: String) {
        val tokens = tokenizer.tokenize(text)
        val ssb = SpannableStringBuilder(text)
        val highlightColor = ContextCompat.getColor(this, R.color.highlight_word)

        for (tok in tokens) {
            if (!tok.isClickable) continue
            val word = tok.text
            if (word == highlightedWord) {
                ssb.setSpan(
                    BackgroundColorSpan(highlightColor),
                    tok.start,
                    tok.end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            ssb.setSpan(
                object : ClickableSpan() {
                    override fun onClick(widget: View) {
                        onWordTapped(word)
                    }

                    override fun updateDrawState(ds: TextPaint) {
                        ds.isUnderlineText = false
                        ds.color = ContextCompat.getColor(this@MainActivity, R.color.text_primary)
                    }
                },
                tok.start,
                tok.end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }

        tv.text = ssb
        tv.movementMethod = LinkMovementMethod.getInstance()
        tv.highlightColor = Color.TRANSPARENT
    }

    private fun onWordTapped(word: String) {
        highlightedWord = word
        binding.etSelectedWord.setText(word)
        binding.etSelectedWord.setSelection(word.length)
        cardClickedWords.add(word)
        rebuildWordChips()

        currentCard()?.let { card ->
            setClickableChineseText(binding.tvQuestion, card.question)
            renderAnswerText(card.activeAnswer())
        }
    }

    private fun rebuildWordChips() {
        val container = binding.wordChipContainer
        container.removeAllViews()
        if (cardClickedWords.isEmpty()) {
            val hint = TextView(this).apply {
                text = "터치한 단어가 여기에 버튼으로 모입니다 (예: 麻烦 → '麻烦 병음 뜻 예문')"
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            }
            container.addView(hint)
            return
        }

        val density = resources.displayMetrics.density
        for (word in cardClickedWords) {
            val chip = TextView(this).apply {
                text = "✨ $word"
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.primary))
                setBackgroundResource(R.drawable.bg_word_chip)
                setPadding((10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.marginEnd = (6 * density).toInt()
                layoutParams = lp
                setOnClickListener {
                    binding.etSelectedWord.setText(word)
                    launchGeminiSearch("$word 병음 뜻 예문")
                }
            }
            container.addView(chip)
        }
    }

    private fun launchGeminiSearch(query: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Gemini Query", query))
        Toast.makeText(this, "제미나이 검색어 복사됨: $query", Toast.LENGTH_SHORT).show()

        val url = "https://gemini.google.com/app?q=${Uri.encode(query)}"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        try {
            startActivity(intent)
        } catch (_: Exception) {
            val fallback = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=${Uri.encode(query)}"))
            startActivity(fallback)
        }
    }

    private fun speakChinese(text: String) {
        if (!ttsReady) {
            AlertDialog.Builder(this)
                .setTitle("중국어 TTS 음성 안내")
                .setMessage("기기에 중국어(간체) TTS 음성 데이터가 설치되어 있지 않습니다. TTS 설정 화면으로 이동할까요?")
                .setPositiveButton("설정 열기") { _, _ ->
                    try {
                        startActivity(Intent("com.android.settings.TTS_SETTINGS"))
                    } catch (_: Exception) {
                        Toast.makeText(this, "설정 > 일반 > 글자 읽어주기에서 중국어 음성을 설치해 주세요.", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("닫기", null)
                .show()
            return
        }
        tts?.setSpeechRate(ttsRate)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "tsc_tts_${System.currentTimeMillis()}")
    }

    // ==================== Filtering (Persistent Multi-Part, Multi-Level & Preserved Shuffle) ====================
    private fun applyFilters(resetIndex: Boolean, preferredCardId: String? = null) {
        // Drop any saved part that no longer exists in allCards
        val availableParts = allCards.map { it.part }.toSet()
        if (selectedParts.isNotEmpty()) {
            selectedParts.retainAll(availableParts)
        }

        filteredCards = allCards.filter { card ->
            val partOk = selectedParts.isEmpty() || selectedParts.contains(card.part)
            val levelOk = selectedLevels.isEmpty() || selectedLevels.contains(card.level)
            partOk && levelOk
        }.toMutableList()

        if (shuffleEnabled) {
            // Ensure shuffledOrder exists and includes any new cards without reshuffling existing ones
            if (shuffledOrder.isEmpty()) {
                shuffledOrder = allCards.map { it.id }.shuffled().toMutableList()
                saveFilterSettings()
            } else {
                val existingSet = shuffledOrder.toHashSet()
                val missing = allCards.map { it.id }.filter { !existingSet.contains(it) }
                if (missing.isNotEmpty()) {
                    shuffledOrder.addAll(missing)
                    saveFilterSettings()
                }
            }
            val orderMap = shuffledOrder.withIndex().associate { it.value to it.index }
            filteredCards.sortBy { orderMap[it.id] ?: Int.MAX_VALUE }
        } else {
            filteredCards.sortWith(compareBy<FlashCard> { it.part }.thenBy { it.no })
        }

        if (!preferredCardId.isNullOrEmpty()) {
            val found = filteredCards.indexOfFirst { it.id == preferredCardId }
            currentIndex = if (found >= 0) found else 0
        } else if (resetIndex || currentIndex >= filteredCards.size) {
            currentIndex = 0
        }

        val partLabel = if (selectedParts.isEmpty()) "전체 Part" else "Part " + selectedParts.sorted().joinToString(",")
        val levelLabel = if (selectedLevels.isEmpty()) "전체 Level" else selectedLevels.sorted().joinToString(",") { "L$it" }
        val orderLabel = if (shuffleEnabled) " · 랜덤유지" else ""
        binding.tvFilterSummary.text = "필터: $partLabel · $levelLabel$orderLabel"

        saveLastCardId()
        renderCurrentCard()
    }

    // ==================== Full-Deck Search (Question & Answer) ====================
    private fun showSearchDialog(initialQuery: String = "") {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_search, null)
        val etQuery = view.findViewById<EditText>(R.id.etSearchQuery)
        val tvCount = view.findViewById<TextView>(R.id.tvSearchCount)
        val lvResults = view.findViewById<ListView>(R.id.lvSearchResults)

        val matchedCards = mutableListOf<FlashCard>()
        val displayRows = mutableListOf<String>()
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, displayRows)
        lvResults.adapter = adapter

        fun updateResults(rawQuery: String) {
            val q = rawQuery.trim()
            matchedCards.clear()
            displayRows.clear()
            if (q.isEmpty()) {
                tvCount.text = "전체 ${allCards.size}문항 중 검색할 단어나 표현을 입력하세요."
            } else {
                for (card in allCards) {
                    val inQ = card.question.contains(q, ignoreCase = true)
                    val inA = card.answer.contains(q, ignoreCase = true)
                    val inB = card.answerB.contains(q, ignoreCase = true)
                    if (inQ || inA || inB) {
                        matchedCards.add(card)
                        val locs = mutableListOf<String>()
                        if (inQ) locs.add("문제")
                        if (inA) locs.add("답안A")
                        if (inB) locs.add("답안B")
                        val where = locs.joinToString("·")
                        val qPreview = if (card.question.length > 34) card.question.substring(0, 34) + "…" else card.question
                        val previewSrc = if (inB && !inA) card.answerB else card.activeAnswer()
                        val aTag = if (inB && !inA) "B" else card.selectedAnswer
                        val aPreview = if (previewSrc.length > 42) previewSrc.substring(0, 42) + "…" else previewSrc
                        displayRows.add("[Part ${card.part} · No.${card.no} | ${card.levelLabel()} | $where]\nQ: $qPreview\n$aTag: $aPreview")
                    }
                }
                tvCount.text = if (matchedCards.isEmpty()) {
                    "'$q' 검색 결과가 없습니다."
                } else {
                    "'$q' 검색 결과: ${matchedCards.size}문항 (터치하면 이동)"
                }
            }
            adapter.notifyDataSetChanged()
        }

        etQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateResults(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        val dialog = AlertDialog.Builder(this)
            .setTitle("🔍 전체 단어장 검색")
            .setView(view)
            .setNegativeButton("닫기", null)
            .create()

        lvResults.setOnItemClickListener { _, _, position, _ ->
            val target = matchedCards.getOrNull(position) ?: return@setOnItemClickListener
            val queryStr = etQuery.text.toString().trim()
            dialog.dismiss()

            // If target card is currently excluded by Part/Level filter, expand filter so it is visible
            var filterChanged = false
            if (selectedParts.isNotEmpty() && !selectedParts.contains(target.part)) {
                selectedParts.add(target.part)
                filterChanged = true
            }
            if (selectedLevels.isNotEmpty() && !selectedLevels.contains(target.level)) {
                selectedLevels.add(target.level)
                filterChanged = true
            }
            if (filterChanged) {
                saveFilterSettings()
                Toast.makeText(this, "해당 문항을 표시하도록 필터에 Part ${target.part} / ${target.levelLabel()}을(를) 포함했습니다.", Toast.LENGTH_SHORT).show()
            }

            applyFilters(resetIndex = false, preferredCardId = target.id)
            if (queryStr.isNotEmpty()) {
                val inA = target.answer.contains(queryStr, ignoreCase = true)
                val inB = target.answerB.contains(queryStr, ignoreCase = true)
                if (inB && !inA && target.selectedAnswer != "B") {
                    target.selectedAnswer = "B"
                    repository.saveCards(allCards)
                    updateAnswerABButtons(target)
                } else if (inA && !inB && target.selectedAnswer != "A") {
                    target.selectedAnswer = "A"
                    repository.saveCards(allCards)
                    updateAnswerABButtons(target)
                }
                highlightedWord = queryStr
                binding.etSelectedWord.setText(queryStr)
                setClickableChineseText(binding.tvQuestion, target.question)
                renderAnswerText(target.activeAnswer())
                if ((inA || inB) && !target.question.contains(queryStr, ignoreCase = true)) {
                    revealAnswer()
                }
            }
        }

        if (initialQuery.isNotEmpty()) {
            etQuery.setText(initialQuery)
            etQuery.setSelection(initialQuery.length)
        } else {
            updateResults("")
        }
        dialog.show()
    }

    private fun showFilterDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_filter, null)
        val partContainer = view.findViewById<LinearLayout>(R.id.partCheckboxContainer)
        val levelContainer = view.findViewById<LinearLayout>(R.id.levelCheckboxContainer)
        val cbShuffle = view.findViewById<CheckBox>(R.id.cbShuffle)
        val btnReshuffle = view.findViewById<Button>(R.id.btnReshuffle)
        cbShuffle.isChecked = shuffleEnabled

        var reshuffleRequested = false
        btnReshuffle.setOnClickListener {
            cbShuffle.isChecked = true
            reshuffleRequested = true
            // Immediately generate a new random order so user can click multiple times
            shuffledOrder = allCards.map { it.id }.shuffled().toMutableList()
            Toast.makeText(this, "새 랜덤 순서가 준비되었습니다. [적용]을 누르세요.", Toast.LENGTH_SHORT).show()
        }

        val availableParts = allCards.map { it.part }.distinct().sorted()
        val partCheckboxes = mutableMapOf<Int, CheckBox>()
        for (p in availableParts) {
            val count = allCards.count { it.part == p }
            val cb = CheckBox(this).apply {
                text = "Part $p (${count}문항)"
                isChecked = selectedParts.isEmpty() || selectedParts.contains(p)
            }
            partCheckboxes[p] = cb
            partContainer.addView(cb)
        }

        val levelCheckboxes = mutableMapOf<Int, CheckBox>()
        for (lv in 1..4) {
            val count = allCards.count { it.level == lv }
            val cb = CheckBox(this).apply {
                text = "L$lv (${count}문항)"
                isChecked = selectedLevels.isEmpty() || selectedLevels.contains(lv)
            }
            levelCheckboxes[lv] = cb
            levelContainer.addView(cb)
        }

        AlertDialog.Builder(this)
            .setTitle("Part / Level 학습 필터")
            .setView(view)
            .setPositiveButton("적용") { _, _ ->
                val chosenParts = partCheckboxes.filterValues { it.isChecked }.keys
                selectedParts.clear()
                if (chosenParts.size < availableParts.size) {
                    selectedParts.addAll(chosenParts)
                }

                val chosenLevels = levelCheckboxes.filterValues { it.isChecked }.keys
                selectedLevels.clear()
                if (chosenLevels.size < 4) {
                    selectedLevels.addAll(chosenLevels)
                }

                val wasShuffle = shuffleEnabled
                shuffleEnabled = cbShuffle.isChecked
                if (shuffleEnabled && (!wasShuffle || shuffledOrder.isEmpty()) && !reshuffleRequested) {
                    if (shuffledOrder.isEmpty()) {
                        shuffledOrder = allCards.map { it.id }.shuffled().toMutableList()
                    }
                }
                saveFilterSettings()
                applyFilters(resetIndex = true)
            }
            .setNeutralButton("전체 초기화") { _, _ ->
                selectedParts.clear()
                selectedLevels.clear()
                shuffleEnabled = false
                shuffledOrder.clear()
                saveFilterSettings()
                applyFilters(resetIndex = true)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    // ==================== Font & Line Spacing Customization Menu ====================
    private fun showFontDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_font, null)
        val tvLabel = view.findViewById<TextView>(R.id.tvFontSizeLabel)
        val seek = view.findViewById<SeekBar>(R.id.seekFontSize)
        val tvLineLabel = view.findViewById<TextView>(R.id.tvLineSpacingLabel)
        val seekLine = view.findViewById<SeekBar>(R.id.seekLineSpacing)
        val rgFamily = view.findViewById<RadioGroup>(R.id.rgFontFamily)
        val cbBold = view.findViewById<CheckBox>(R.id.cbBold)
        val tvPreview = view.findViewById<TextView>(R.id.tvFontPreview)

        var tempSize = fontSizeSp
        var tempLineSpacing = lineSpacingMult
        var tempFamily = fontFamilyIdx
        var tempBold = fontBold

        fun updatePreview() {
            tvLabel.text = "글자 크기: ${tempSize.toInt()}sp"
            tvLineLabel.text = String.format(Locale.US, "줄간 간격: %.1f배", tempLineSpacing)
            tvPreview.textSize = tempSize
            tvPreview.setLineSpacing(0f, tempLineSpacing)
            val baseTf = when (tempFamily) {
                1 -> Typeface.SERIF
                2 -> Typeface.MONOSPACE
                else -> Typeface.SANS_SERIF
            }
            tvPreview.setTypeface(baseTf, if (tempBold) Typeface.BOLD else Typeface.NORMAL)
        }

        seek.progress = (tempSize - 14f).toInt().coerceIn(0, 18)
        seekLine.progress = kotlin.math.round((tempLineSpacing - 1.0f) * 10f).toInt().coerceIn(0, 12)
        when (tempFamily) {
            1 -> rgFamily.check(R.id.rbSerif)
            2 -> rgFamily.check(R.id.rbMono)
            else -> rgFamily.check(R.id.rbSans)
        }
        cbBold.isChecked = tempBold
        updatePreview()

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                tempSize = 14f + progress
                updatePreview()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        seekLine.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                tempLineSpacing = 1.0f + progress * 0.1f
                updatePreview()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        rgFamily.setOnCheckedChangeListener { _, checkedId ->
            tempFamily = when (checkedId) {
                R.id.rbSerif -> 1
                R.id.rbMono -> 2
                else -> 0
            }
            updatePreview()
        }
        cbBold.setOnCheckedChangeListener { _, isChecked ->
            tempBold = isChecked
            updatePreview()
        }

        AlertDialog.Builder(this)
            .setTitle("폰트 및 줄간 간격 설정")
            .setView(view)
            .setPositiveButton("저장") { _, _ ->
                fontSizeSp = tempSize
                lineSpacingMult = tempLineSpacing
                fontFamilyIdx = tempFamily
                fontBold = tempBold
                prefs.edit()
                    .putFloat("font_size", fontSizeSp)
                    .putFloat("line_spacing", lineSpacingMult)
                    .putInt("font_family", fontFamilyIdx)
                    .putBoolean("font_bold", fontBold)
                    .apply()
                applyFontSettings()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun applyFontSettings() {
        val baseTf = when (fontFamilyIdx) {
            1 -> Typeface.SERIF
            2 -> Typeface.MONOSPACE
            else -> Typeface.SANS_SERIF
        }
        val style = if (fontBold) Typeface.BOLD else Typeface.NORMAL
        binding.tvQuestion.textSize = fontSizeSp
        binding.tvQuestion.setTypeface(baseTf, style)
        binding.tvQuestion.setLineSpacing(0f, lineSpacingMult)

        binding.tvAnswer.textSize = (fontSizeSp - 1f).coerceAtLeast(13f)
        binding.tvAnswer.setTypeface(baseTf, style)
        binding.tvAnswer.setLineSpacing(0f, lineSpacingMult)
    }

    // ==================== Main Menu (Shuffle, Excel Import/Export, Add/Edit, TTS, Reset Panes) ====================
    private fun showMainMenuDialog() {
        val items = arrayOf(
            "🔀 문제 순서 다시 랜덤 섞기 (순서 유지)",
            "📥 엑셀(.xlsx) 가져오기 (현재 목록 교체 · 모두 L1)",
            "➕ 엑셀(.xlsx) 추가 가져오기 (기존 목록에 추가 · L1)",
            "📤 엑셀(.xlsx) 파일로 내보내기 (레벨 포함)",
            "✏️ 새 문항 직접 추가하기",
            "📝 현재 문항 수정 / 삭제하기",
            "🔊 TTS 말하기 속도 조절 (현재: ${ttsRate}x)",
            "↕️ 4분할 창 크기 기본값으로 초기화",
            "🔄 내장 기본 단어장(Part 3~7 전체) 불러오기"
        )
        AlertDialog.Builder(this)
            .setTitle("TSC 단어장 메뉴")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> performReshuffle(showToast = true)
                    1 -> {
                        pendingImportReplace = true
                        importXlsxLauncher.launch(arrayOf(
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                            "*/*"
                        ))
                    }
                    2 -> {
                        pendingImportReplace = false
                        importXlsxLauncher.launch(arrayOf(
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                            "*/*"
                        ))
                    }
                    3 -> exportXlsxLauncher.launch("TSC_단어장_내보내기.xlsx")
                    4 -> showAddOrEditCardDialog(null)
                    5 -> currentCard()?.let { showAddOrEditCardDialog(it) }
                        ?: Toast.makeText(this, "수정할 문항이 없습니다.", Toast.LENGTH_SHORT).show()
                    6 -> showTtsRateDialog()
                    7 -> resetPaneWeights()
                    8 -> {
                        AlertDialog.Builder(this)
                            .setTitle("내장 기본 단어장 불러오기")
                            .setMessage("앱에 내장된 최신 Part 3~7 전체(7부분 4컷 그림 포함)로 목록을 교체할까요? (모든 문항이 L1로 초기화됩니다)")
                            .setPositiveButton("불러오기") { _, _ ->
                                val bundled = repository.loadBundledDefault()
                                if (bundled.isNotEmpty()) {
                                    allCards = bundled
                                    shuffledOrder.clear()
                                    repository.saveCards(allCards)
                                    saveFilterSettings()
                                    applyFilters(resetIndex = true)
                                    Toast.makeText(this, "총 ${allCards.size}문항(7부분 그림 포함)을 불러왔습니다!", Toast.LENGTH_LONG).show()
                                }
                            }
                            .setNegativeButton("취소", null)
                            .show()
                    }
                }
            }
            .show()
    }

    private fun showTtsRateDialog() {
        val labels = arrayOf("0.7x (느리게)", "0.85x (조금 느리게)", "0.9x (권장)", "1.0x (보통)", "1.2x (빠르게)")
        val rates = floatArrayOf(0.7f, 0.85f, 0.9f, 1.0f, 1.2f)
        val cur = rates.indexOfFirst { kotlin.math.abs(it - ttsRate) < 0.03f }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("중국어 TTS 속도 선택")
            .setSingleChoiceItems(labels, cur) { dialog, which ->
                ttsRate = rates[which]
                prefs.edit().putFloat("tts_rate", ttsRate).apply()
                tts?.setSpeechRate(ttsRate)
                Toast.makeText(this, "TTS 속도가 ${ttsRate}x로 설정되었습니다.", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun showAddOrEditCardDialog(existing: FlashCard?) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_edit_card, null)
        val etPart = view.findViewById<EditText>(R.id.etPart)
        val etNo = view.findViewById<EditText>(R.id.etNo)
        val etQuestion = view.findViewById<EditText>(R.id.etQuestion)
        val etAnswer = view.findViewById<EditText>(R.id.etAnswer)
        val etAnswerB = view.findViewById<EditText>(R.id.etAnswerB)

        if (existing != null) {
            etPart.setText(existing.part.toString())
            etNo.setText(existing.no.toString())
            etQuestion.setText(existing.question)
            if (existing.part == 7 || existing.hasImage()) {
                etQuestion.hint = "문제 (7부분 그림 문항은 비워두어도 됩니다)"
            }
            etAnswer.setText(existing.answer)
            etAnswerB.setText(existing.answerB)
        } else {
            val defaultPart = currentCard()?.part ?: 3
            val nextNo = (allCards.filter { it.part == defaultPart }.maxOfOrNull { it.no } ?: 0) + 1
            etPart.setText(defaultPart.toString())
            etNo.setText(nextNo.toString())
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "새 문항 추가 (최초 L1)" else "문항 수정")
            .setView(view)
            .setPositiveButton("저장") { _, _ ->
                val part = etPart.text.toString().toIntOrNull() ?: 3
                val no = etNo.text.toString().toIntOrNull() ?: 1
                val q = etQuestion.text.toString().trim()
                val a = etAnswer.text.toString().trim()
                val b = etAnswerB.text.toString().trim()
                val isImageOrPart7 = (part == 7) || (existing != null && existing.hasImage())
                if ((!isImageOrPart7 && q.isEmpty()) || (a.isEmpty() && b.isEmpty())) {
                    val msg = if (isImageOrPart7) {
                        "답안(A 또는 B)을 하나 이상 입력해 주세요."
                    } else {
                        "문제와 답안(A)을 모두 입력해 주세요."
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val targetId: String
                if (existing == null) {
                    val newCard = FlashCard(part = part, no = no, question = q, answer = a, level = 1, answerB = b)
                    allCards.add(newCard)
                    targetId = newCard.id
                } else {
                    existing.part = part
                    existing.no = no
                    existing.question = q
                    existing.answer = a
                    existing.answerB = b
                    if (b.isBlank()) existing.selectedAnswer = "A"
                    targetId = existing.id
                }
                repository.saveCards(allCards)
                applyFilters(resetIndex = false, preferredCardId = targetId)
                Toast.makeText(this, "저장되었습니다.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("취소", null)

        if (existing != null) {
            builder.setNeutralButton("삭제") { _, _ ->
                allCards.removeAll { it.id == existing.id }
                shuffledOrder.removeAll { it == existing.id }
                repository.saveCards(allCards)
                saveFilterSettings()
                applyFilters(resetIndex = false)
                Toast.makeText(this, "문항이 삭제되었습니다.", Toast.LENGTH_SHORT).show()
            }
        }
        builder.show()
    }

    private fun importExcelFromUri(uri: Uri, replace: Boolean) {
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                val imported = XlsxHelper.readCards(input, repository.imageDir)
                if (imported.isEmpty()) {
                    Toast.makeText(this, "엑셀 파일에서 문항을 찾지 못했습니다. (Part, No., Question, Answer 열 확인)", Toast.LENGTH_LONG).show()
                    return
                }
                if (replace) {
                    allCards = imported.toMutableList()
                    shuffledOrder.clear()
                } else {
                    allCards.addAll(imported)
                }
                repository.saveCards(allCards)
                saveFilterSettings()
                applyFilters(resetIndex = true)
                Toast.makeText(this, "${imported.size}개 문항을 성공적으로 불러왔습니다!", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "엑셀 불러오기 오류: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun exportExcelToUri(uri: Uri) {
        try {
            contentResolver.openOutputStream(uri)?.use { output ->
                XlsxHelper.writeCards(output, allCards)
                Toast.makeText(this, "총 ${allCards.size}개 문항을 엑셀(.xlsx)로 내보냈습니다!", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "엑셀 내보내기 오류: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ==================== Draggable 4-Pane Resizing & Question Minimize ====================
    private fun applyPaneWeightsFromPrefs() {
        val w1 = prefs.getFloat("w_pane1", 1.35f)
        val w2 = prefs.getFloat("w_pane2", 2.35f)
        val w3 = prefs.getFloat("w_pane3", 3.60f)
        val w4 = prefs.getFloat("w_pane4", 2.70f)

        setPaneWeight(binding.pane1, w1)
        setPaneWeight(binding.pane4, w4)

        val unifiedPart7 = isUnifiedPart7(currentCard())
        if (unifiedPart7) {
            binding.pane2.visibility = View.GONE
            binding.divider23.visibility = View.GONE
            setPaneWeight(binding.pane3, w3 + w2)
            return
        }
        binding.pane2.visibility = View.VISIBLE

        val hdrLp = binding.questionHeader.layoutParams as LinearLayout.LayoutParams
        val density = resources.displayMetrics.density
        if (isQuestionMinimized) {
            binding.scrollQuestion.visibility = View.GONE
            binding.divider23.visibility = View.GONE
            binding.btnMinimizeQuestion.text = "🔽 펼치기"
            hdrLp.bottomMargin = 0
            binding.questionHeader.layoutParams = hdrLp

            val p2Lp = binding.pane2.layoutParams as LinearLayout.LayoutParams
            p2Lp.height = LinearLayout.LayoutParams.WRAP_CONTENT
            p2Lp.weight = 0f
            binding.pane2.layoutParams = p2Lp

            // Give all of minimized Pane 2's area directly to Pane 3 (Answer)
            setPaneWeight(binding.pane3, w3 + w2)
        } else {
            binding.scrollQuestion.visibility = View.VISIBLE
            binding.divider23.visibility = View.VISIBLE
            binding.btnMinimizeQuestion.text = "🔼 접기"
            hdrLp.bottomMargin = (4 * density).toInt()
            binding.questionHeader.layoutParams = hdrLp

            setPaneWeight(binding.pane2, w2)
            setPaneWeight(binding.pane3, w3)
        }
    }

    private fun resetPaneWeights() {
        isQuestionMinimized = false
        prefs.edit()
            .putBoolean("question_minimized", false)
            .putFloat("w_pane1", 1.35f)
            .putFloat("w_pane2", 2.35f)
            .putFloat("w_pane3", 3.60f)
            .putFloat("w_pane4", 2.70f)
            .apply()
        applyPaneWeightsFromPrefs()
        Toast.makeText(this, "4개 창 크기가 기본값으로 초기화되었습니다.", Toast.LENGTH_SHORT).show()
    }

    private fun setPaneWeight(view: View, weight: Float) {
        val lp = view.layoutParams as LinearLayout.LayoutParams
        lp.height = 0
        lp.weight = weight
        view.layoutParams = lp
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDragDividers() {
        attachDivider(binding.divider12, binding.pane1, binding.pane2, "w_pane1", "w_pane2", minTop = 0.9f, minBottom = 1.2f)
        attachDivider(binding.divider23, binding.pane2, binding.pane3, "w_pane2", "w_pane3", minTop = 1.2f, minBottom = 1.5f)
        attachDivider(binding.divider34, binding.pane3, binding.pane4, "w_pane3", "w_pane4", minTop = 1.5f, minBottom = 1.6f)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDivider(
        handle: View,
        topPane: View,
        bottomPane: View,
        topKey: String,
        bottomKey: String,
        minTop: Float,
        minBottom: Float
    ) {
        var lastY = 0f
        handle.setOnTouchListener { _, event ->
            if ((isQuestionMinimized || isUnifiedPart7(currentCard())) && (handle == binding.divider12 || handle == binding.divider23)) {
                return@setOnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - lastY
                    lastY = event.rawY
                    val totalHeight = (binding.rootContainer.height.toFloat()).coerceAtLeast(1f)
                    val totalWeight = getPaneWeight(binding.pane1) +
                        getPaneWeight(binding.pane2) +
                        getPaneWeight(binding.pane3) +
                        getPaneWeight(binding.pane4)
                    val deltaWeight = (dy / totalHeight) * totalWeight

                    val curTop = getPaneWeight(topPane)
                    val curBottom = getPaneWeight(bottomPane)
                    val sum = curTop + curBottom
                    val newTop = (curTop + deltaWeight).coerceIn(minTop, sum - minBottom)
                    val newBottom = sum - newTop

                    setPaneWeight(topPane, newTop)
                    setPaneWeight(bottomPane, newBottom)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val saveTop = if ((isQuestionMinimized || isUnifiedPart7(currentCard())) && topKey == "w_pane3") {
                        (getPaneWeight(topPane) - prefs.getFloat("w_pane2", 2.35f)).coerceAtLeast(1.5f)
                    } else {
                        getPaneWeight(topPane)
                    }
                    prefs.edit()
                        .putFloat(topKey, saveTop)
                        .putFloat(bottomKey, getPaneWeight(bottomPane))
                        .apply()
                    true
                }
                else -> false
            }
        }
    }

    private fun getPaneWeight(view: View): Float {
        return (view.layoutParams as LinearLayout.LayoutParams).weight
    }
}
