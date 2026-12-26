package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.widget.NestedScrollView
import androidx.core.widget.TextViewCompat
import com.google.android.material.slider.Slider
import minty.emanata.R
import minty.emanata.ai.AiModel
import minty.emanata.ai.AiStep
import minty.emanata.ai.DeviceModels
import minty.emanata.ai.JpegLevelModel
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.ModelNames
import minty.emanata.ai.ModelRatings
import minty.emanata.ai.ModelRefusal
import minty.emanata.ai.PageTimes
import minty.emanata.ai.RatingCategory
import minty.emanata.util.Locales
import minty.emanata.util.asSentence
import minty.emanata.util.listed
import java.util.EnumMap
import kotlin.math.roundToInt

/**
 * An AI step's model picker, shared by Settings ([AiChoiceDialog]) and the reader sheet: a row
 * per choice ([PickerRows]) with a radio button, its short name (marked when it is the
 * default), its speed in stars and an info button, which shows the model's full name and size,
 * its ratings and what it does, and hides them again. A model this device can't run ([DeviceModels])
 * says so in place of its speed and is not picked. A family's row has a level slider. A
 * tap on a row picks it ([onPick], done: the dialog closes); letting go of a slider picks the
 * family at that level ([onPick], not done: the picker stays open, its radio moved). A slider
 * moved by keyboard, switch or screen reader picks once it rests [SETTLE_MS], loses focus, or
 * the picker closes ([flush]), so stepping across levels picks only the last. A family's level
 * picked is remembered for [step] ([PickerLevels]): its slider shows it while another row is
 * picked, and picks nothing until moved or its row tapped. [openKeys]: the keys
 * ([PickerRow.key]) of the rows whose info shows; [startY]: where the list starts (both as
 * [expandedKeys] and [scrollY] left them, across a rebuilt dialog). Else it opens where
 * [step]'s picker was left while the app runs, in Settings or the reader alike, so a row sits
 * where it sat when last tapped; scrolled the least that shows the picked row whole, when
 * that row is not ([inSight]). Stars and the slow line state each model's page time as
 * [pageMs] gives it (this device's, [ModelText.pageMs]).
 */
class ModelPicker(
    private val context: Context,
    private val step: AiStep,
    rows: List<PickerRow>,
    private val pageMs: (AiModel) -> Long,
    current: String?,
    openKeys: Collection<String> = emptySet(),
    startY: Int? = null,
    private val onPick: (id: String?, done: Boolean) -> Unit
) {
    /** The id picked, null for none. */
    var picked: String? = current
        private set

    private val fastest = ModelRatings.fastestMs(pageMs)

    /** Large text on a phone has no room for a rating's words beside its label and star: they go under both. */
    private val worseBelow = Compact.of(context.resources) && Compact.textScale(context.resources) > Compact.LARGE_TEXT

    private val levels = PickerLevels(context)
    private val handler = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null
    private val list = LinearLayout(context).apply {
        id = R.id.ai_model_list
        orientation = LinearLayout.VERTICAL
        setPadding(0, context.resources.getDimensionPixelSize(R.dimen.ai_model_row_padding), 0, 0)
    }

    /** The picker, scrolling. */
    val view: View = NestedScrollView(context).apply { addView(list, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }

    private val holders: List<Holder> = rows.map { Holder(it, it.key in openKeys) }

    /** The keys of the rows whose info shows. */
    val expandedKeys: ArrayList<String> get() = holders.filter { it.expanded }.mapTo(ArrayList()) { it.row.key }

    /** How far the list is scrolled. */
    val scrollY: Int get() = view.scrollY

    init {
        for (h in holders) list.addView(h.item)
        // Read now: focus may scroll the list before it is laid out.
        val left = Left.at(context, step) ?: 0
        view.post {
            val scroll = view as NestedScrollView
            scroll.scrollTo(0, startY ?: opening(left))
            Left.keep(context, step, scroll.scrollY)
            scroll.setOnScrollChangeListener { _: NestedScrollView, _: Int, y: Int, _: Int, _: Int -> Left.keep(context, step, y) }
        }
    }

    /** Where the laid-out list starts from [left]: there, or moved the least that shows the picked row whole ([inSight]). */
    private fun opening(left: Int): Int {
        val shown = view.height - view.paddingTop - view.paddingBottom
        val y = left.coerceIn(0, (list.height - shown).coerceAtLeast(0))
        val row = holders.firstOrNull { it.chosen }?.item ?: return y
        return inSight(y, list.top + row.top, list.top + row.bottom, shown)
    }

    private fun pick(id: String?, done: Boolean) {
        cancelPending()
        picked = id
        if (id != null) holders.firstOrNull { it.row.family && it.row.indexOf(id) >= 0 }?.let { levels.put(step, it.row.group, id) }
        for (h in holders) h.bindChecked()
        onPick(id, done)
    }

    /** Runs [r] once the slider has rested [SETTLE_MS], dropping one still waiting. */
    private fun settle(r: () -> Unit) {
        cancelPending()
        val run = Runnable { pending = null; r() }
        pending = run
        handler.postDelayed(run, SETTLE_MS)
    }

    private fun cancelPending() {
        pending?.let(handler::removeCallbacks)
        pending = null
    }

    /** Picks at once a slider level still waiting to settle; for the picker closing. */
    fun flush() {
        val run = pending ?: return
        cancelPending()
        run.run()
    }

    private fun stars(halves: Int): String = Locales.decimal(context.resources, halves / 2.0, 1)

    /** What a screen reader says of rating [halves] under [label]. */
    private fun said(label: String, halves: Int): String =
        if (halves == ModelRatings.WORSE) context.getString(R.string.ai_rating_worse_stars, label)
        else context.getString(R.string.ai_rating_stars, label, stars(halves))

    private inner class Holder(val row: PickerRow, open: Boolean) {
        val item: View = LayoutInflater.from(context).inflate(R.layout.item_ai_model, list, false)
        private val main: View = item.findViewById(R.id.ai_model_row)
        private val check: RadioButton = item.findViewById(R.id.ai_model_check)
        private val name: TextView = item.findViewById(R.id.ai_model_name)
        private val speedLine: View = item.findViewById(R.id.ai_model_speed_line)
        private val speed: StarsView = item.findViewById(R.id.ai_model_speed)
        private val refusal: TextView = item.findViewById(R.id.ai_model_refusal)
        private val info: ImageButton = item.findViewById(R.id.ai_model_info)
        private val levelBox: View = item.findViewById(R.id.ai_model_level)
        private val slider: Slider = item.findViewById(R.id.ai_model_level_slider)
        private val levelName: TextView = item.findViewById(R.id.ai_model_level_name)
        private val details: View = item.findViewById(R.id.ai_model_details)
        private val fullName: TextView = item.findViewById(R.id.ai_model_full_name)
        private val ratings: TableLayout = item.findViewById(R.id.ai_model_ratings)
        private val description: TextView = item.findViewById(R.id.ai_model_description)

        /** The level shown: the picked one, else the one remembered while still offered ([PickerLevels]), else the family's first ([PickerRow.firstLevel]). */
        private var level = row.indexOf(picked).takeIf { it >= 0 }
            ?: levels.get(step, row.group)?.takeIf { row.family }?.let(row::indexOf)?.takeIf { it >= 0 }
            ?: row.firstLevel.coerceAtLeast(0)
        var expanded = open && row.models.isNotEmpty()
            private set
        private var tracking = false

        private val model: AiModel? get() = row.models.getOrNull(level)

        val chosen: Boolean get() = if (row.models.isEmpty()) picked == null else row.indexOf(picked) >= 0

        private val rowName: String = row.models.singleOrNull()?.let { ModelNames.short(context, it) } ?: row.name

        private val title: String = if (row.models.any { ModelCatalog.isDefault(it.id) }) context.getString(R.string.ai_model_default, rowName) else rowName

        /** Why this device can't run the row's model; null when it can. */
        private val refused: String? =
            row.models.singleOrNull()?.takeUnless(DeviceModels::runs)?.let { ModelText.refused(context, it, ModelRefusal.DOES_NOT_RUN) }

        init {
            // Rows share view ids, so a rebuilt dialog's saved view state would cross between them (a slider getting another's level); the picker restores its own.
            item.isSaveFromParentEnabled = false
            name.text = title
            if (refused == null) {
                main.setOnClickListener { pick(model?.id, true) }
            } else {
                for (v in listOf(main, check, name)) v.isEnabled = false
                name.alpha = DISABLED_ALPHA
                refusal.text = refused
                refusal.visibility = View.VISIBLE
            }
            ViewCompat.setAccessibilityDelegate(main, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = RadioButton::class.java.name
                    info.isCheckable = true
                    @Suppress("DEPRECATION") // Its replacement, a checked state, is newer than the core library's minimum.
                    info.isChecked = chosen
                }
            })
            if (row.models.isEmpty()) {
                info.visibility = View.GONE
                speedLine.visibility = View.GONE
            } else {
                info.setOnClickListener {
                    expanded = !expanded
                    bindDetails()
                }
            }
            if (row.family) {
                levelBox.visibility = View.VISIBLE
                slider.valueTo = row.models.lastIndex.toFloat()
                slider.value = level.toFloat()
                slider.setLabelFormatter { nameOf(it.roundToInt().coerceIn(row.levelNames.indices)) }
                slider.contentDescription = context.getString(R.string.ai_model_level_of, rowName)
                slider.addOnChangeListener { _, value, fromUser ->
                    level = value.roundToInt()
                    bindLevel()
                    // Dragging picks on release; keys and screen readers once the slider rests.
                    if (fromUser && !tracking) settle(::pickLevel)
                }
                slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                    override fun onStartTrackingTouch(slider: Slider) {
                        tracking = true
                    }

                    override fun onStopTrackingTouch(slider: Slider) {
                        tracking = false
                        cancelPending()
                        pickLevel()
                    }
                })
                slider.setOnFocusChangeListener { _, focused -> if (!focused) flush() }
            }
            bindLevel()
            bindChecked()
        }

        /** The name of the family's [i]th level: "4x16", "2", or that the app picks it. */
        private fun nameOf(i: Int): String = if (row.models[i] is JpegLevelModel) context.getString(R.string.ai_level_auto) else row.levelNames[i]

        /** Picks the level shown, unless it is picked already. */
        private fun pickLevel() {
            val id = model?.id ?: return
            if (id != picked) pick(id, false)
        }

        fun bindChecked() {
            check.isChecked = chosen
        }

        /** The level's name, speed and details, and what a screen reader says of the row. */
        private fun bindLevel() {
            val halves = if (row.models.isEmpty() || refused != null) null else row.speed(level, fastest, pageMs)
            speed.halves = halves ?: 0
            if (row.models.isNotEmpty()) speedLine.visibility = if (halves == null) View.GONE else View.VISIBLE
            if (row.family) levelName.text = nameOf(level)
            val speedSaid = halves?.let { said(context.getString(R.string.ai_rating_speed), it) }
            val levelSaid = if (row.family) context.getString(R.string.ai_model_level_said, nameOf(level)) else null
            main.contentDescription = listOfNotNull(title, levelSaid, speedSaid, refused).listed(context)
            bindDetails()
        }

        /** The details under the row, shown while expanded; the info button says which way it goes. */
        private fun bindDetails() {
            if (row.models.isEmpty()) return
            info.contentDescription = context.getString(if (expanded) R.string.ai_model_less_info else R.string.ai_model_more_info, rowName)
            TooltipCompat.setTooltipText(info, info.contentDescription)
            details.visibility = if (expanded) View.VISIBLE else View.GONE
            if (!expanded) return
            val m = model ?: return
            fullName.text = context.getString(R.string.ai_model_entry, ModelNames.full(context, m), ModelText.size(context, m.bytes))
            ratings.removeAllViews()
            // The level's own speed, then what the family offers at its largest level, or the model's ratings.
            if (refused == null) row.speed(level, fastest, pageMs)?.let { ratings.addView(ratingRow(context.getString(R.string.ai_rating_speed), null, it)) }
            val rated = row.ratings(level)
            if (row.sizes && rated.isNotEmpty()) {
                ratings.addView(TextView(context).apply {
                    text = context.getString(R.string.ai_ratings_up_to, row.levelNames.last())
                    TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                    setPadding(0, context.resources.getDimensionPixelSize(R.dimen.ai_model_row_padding), 0, 0)
                })
            }
            for ((category, halves) in rated) {
                ratings.addView(ratingRow(category, halves))
                if (halves == ModelRatings.WORSE && worseBelow) ratings.addView(worse())
            }
            description.text = listOfNotNull(
                ModelText.description(context, m),
                ModelText.slow(context, pageMs(m))
            ).joinToString("\n")
            description.visibility = if (description.text.isEmpty()) View.GONE else View.VISIBLE
        }

        private fun ratingRow(category: RatingCategory, halves: Int): TableRow {
            val (label, hint) = when (category) {
                RatingCategory.CRISP -> R.string.ai_rating_crisp to R.string.ai_rating_crisp_hint
                RatingCategory.COLOR -> R.string.ai_rating_color to R.string.ai_rating_color_hint
                RatingCategory.DETAIL -> R.string.ai_rating_detail to R.string.ai_rating_detail_hint
                RatingCategory.DESHARP -> R.string.ai_rating_desharp to R.string.ai_rating_desharp_hint
                RatingCategory.LINES -> R.string.ai_rating_lines to R.string.ai_rating_lines_hint
            }
            return ratingRow(context.getString(label), context.getString(hint), halves)
        }

        /** The words for a rating that makes things worse; its row says them to screen readers. */
        private fun worse() = TextView(context).apply {
            text = context.getString(R.string.ai_rating_worse)
            TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        /** A ratings row: [label], [halves] as stars, and, unless [worseBelow], words for a rating that makes things worse; [hint] on long press and to screen readers. */
        private fun ratingRow(label: String, hint: String?, halves: Int): TableRow = TableRow(context).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                text = label
                TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                setPaddingRelative(0, 0, context.resources.getDimensionPixelSize(R.dimen.ai_model_name_start), 0)
            })
            // Stars and, for a rating that makes things worse, its words, in one cell: right after the star.
            addView(LinearLayout(context).apply {
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(StarsView(context).apply { this.halves = halves })
                if (halves == ModelRatings.WORSE && !worseBelow) addView(worse().apply { setPaddingRelative(context.resources.getDimensionPixelSize(R.dimen.ai_model_row_end), 0, 0, 0) })
            })
            val padding = context.resources.getDimensionPixelSize(R.dimen.ai_model_rating_padding)
            setPadding(0, padding, 0, padding)
            contentDescription = said(label, halves).let { if (hint == null) it else context.getString(R.string.ai_rating_explained, it, hint.asSentence(context)) }
            ViewCompat.setScreenReaderFocusable(this, true)
            for (i in 0 until childCount) getChildAt(i).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            if (hint != null) TooltipCompat.setTooltipText(this, hint)
        }
    }

    /** Where each step's picker was left, for the life of the app (its application object: one a process). */
    @SuppressLint("StaticFieldLeak") // app is the application context, which lives as long as the process.
    private object Left {
        private var app: Context? = null
        private val y = EnumMap<AiStep, Int>(AiStep::class.java)

        fun at(context: Context, step: AiStep): Int? = of(context)[step]

        fun keep(context: Context, step: AiStep, at: Int) {
            of(context)[step] = at
        }

        private fun of(context: Context): EnumMap<AiStep, Int> {
            val a = context.applicationContext
            if (a !== app) {
                app = a
                y.clear()
            }
            return y
        }
    }

    companion object {
        /** How long a slider moved by keys or a screen reader rests before its level is picked. */
        const val SETTLE_MS = 500L

        /** How strongly the name of a model that can't be picked shows, as Material dims what is disabled. */
        private const val DISABLED_ALPHA = 0.38f

        /**
         * The scroll from [y] that shows a row from [top] to [bottom] whole in a window [shown]
         * high: [y] when it does, else the least move that does (the row's top when it is taller).
         */
        fun inSight(y: Int, top: Int, bottom: Int, shown: Int): Int = when {
            top < y -> top
            bottom > y + shown -> minOf(top, bottom - shown)
            else -> y
        }

        /**
         * The picker of [step]'s models, fastest first on this device ([PageTimes.estimate]),
         * [current] picked (null: none); [openKeys] and [startY] as [ModelPicker] takes them.
         */
        fun of(
            context: Context, step: AiStep, keepSimple: Boolean, current: String?,
            openKeys: Collection<String> = emptySet(), startY: Int? = null,
            onPick: (id: String?, done: Boolean) -> Unit
        ): ModelPicker {
            val pageMs = PageTimes.of(context)::estimate
            return ModelPicker(
                context, step, PickerRows.of(step, keepSimple, current, context.getString(R.string.ai_none), pageMs),
                pageMs, current, openKeys, startY, onPick
            )
        }
    }
}
