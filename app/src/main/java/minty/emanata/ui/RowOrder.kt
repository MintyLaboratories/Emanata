package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import minty.emanata.R

/**
 * The rows of a setting's list put in order by their handles: dragged, or moved a row at a time by
 * a screen reader's "Move up" and "Move down" or, with a handle focused, Alt or Ctrl with the up and
 * down keys. Each step hands its positions to [move].
 */
internal class RowOrder(private val move: (from: Int, to: Int) -> Unit) {

    private val helper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
        override fun onMove(rv: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder): Boolean {
            move(from.bindingAdapterPosition, to.bindingAdapterPosition)
            return true
        }

        override fun canDropOver(rv: RecyclerView, dragged: RecyclerView.ViewHolder, over: RecyclerView.ViewHolder) = over.bindingAdapter === dragged.bindingAdapter

        override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) {
            // Rows are only dragged.
        }

        override fun isLongPressDragEnabled() = false
    })

    /** A dialog's list with id [listId] showing [message] when given, then [rows], ordered by the handles they [bind]. */
    fun list(context: Context, listId: Int, rows: RecyclerView.Adapter<*>, message: CharSequence? = null): RecyclerView = RecyclerView(context).apply {
        id = listId
        layoutManager = LinearLayoutManager(context)
        overScrollMode = View.OVER_SCROLL_NEVER
        adapter = if (message == null) rows else ConcatAdapter(MessageRow(message), rows)
        setPadding(0, (context.resources.displayMetrics.density * 8).toInt(), 0, 0)
        helper.attachToRecyclerView(this)
    }

    /** Makes [handle] move the row of [holder]. */
    @SuppressLint("ClickableViewAccessibility")
    fun bind(holder: RecyclerView.ViewHolder, handle: View) {
        handle.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) helper.startDrag(holder)
            false
        }
        handle.isFocusable = true
        handle.setOnKeyListener { _, code, e ->
            val action = when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> R.id.order_move_up
                KeyEvent.KEYCODE_DPAD_DOWN -> R.id.order_move_down
                else -> null
            }
            if (action == null || !e.isAltPressed && !e.isCtrlPressed) return@setOnKeyListener false
            if (e.action == KeyEvent.ACTION_DOWN) step(holder, action)
            true
        }
        ViewCompat.setAccessibilityDelegate(handle, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                for ((action, label) in listOf(R.id.order_move_up to R.string.order_move_up, R.id.order_move_down to R.string.order_move_down)) {
                    if (target(holder, action) != null) info.addAction(AccessibilityActionCompat(action, host.context.getString(label)))
                }
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean =
                step(holder, action) || super.performAccessibilityAction(host, action, args)
        })
    }

    /** Moves the row of [holder] as [action] says, and keeps it in view; false where it goes no further. */
    private fun step(holder: RecyclerView.ViewHolder, action: Int): Boolean {
        val to = target(holder, action) ?: return false
        val at = holder.bindingAdapterPosition
        val shown = holder.absoluteAdapterPosition - at + to
        move(at, to)
        (holder.itemView.parent as? RecyclerView)?.scrollToPosition(shown)
        return true
    }

    /** Where [action] moves the row of [holder]; null at that end of the list, or for any other action. */
    private fun target(holder: RecyclerView.ViewHolder, action: Int): Int? {
        val at = holder.bindingAdapterPosition
        val last = (holder.bindingAdapter?.itemCount ?: return null) - 1
        return when (action) {
            R.id.order_move_up -> (at - 1).takeIf { it >= 0 }
            R.id.order_move_down -> (at + 1).takeIf { at >= 0 && it <= last }
            else -> null
        }
    }

    /** A dialog's [message] as a row, scrolling with those under it. */
    private class MessageRow(private val message: CharSequence) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_dialog_message, parent, false)) {}

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            holder.itemView.findViewById<TextView>(R.id.dialog_message).text = message
        }
    }
}
