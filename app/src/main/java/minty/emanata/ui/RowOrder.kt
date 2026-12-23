package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import minty.emanata.R

/**
 * The rows of a setting's list put in order by their handles: dragged, or moved a row at a time by
 * a screen reader's "Move up" and "Move down". Each step hands its positions to [move].
 */
internal class RowOrder(private val move: (from: Int, to: Int) -> Unit) {

    private val helper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
        override fun onMove(rv: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder): Boolean {
            move(from.bindingAdapterPosition, to.bindingAdapterPosition)
            return true
        }

        override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) {
            // Rows are only dragged.
        }

        override fun isLongPressDragEnabled() = false
    })

    /** A dialog's list with id [listId] showing [rows], ordered by the handles they [bind]. */
    fun list(context: Context, listId: Int, rows: RecyclerView.Adapter<*>): RecyclerView = RecyclerView(context).apply {
        id = listId
        layoutManager = LinearLayoutManager(context)
        overScrollMode = View.OVER_SCROLL_NEVER
        adapter = rows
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
        ViewCompat.setAccessibilityDelegate(handle, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                for ((action, label) in listOf(R.id.order_move_up to R.string.order_move_up, R.id.order_move_down to R.string.order_move_down)) {
                    if (target(holder, action) != null) info.addAction(AccessibilityActionCompat(action, host.context.getString(label)))
                }
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                val to = target(holder, action) ?: return super.performAccessibilityAction(host, action, args)
                move(holder.bindingAdapterPosition, to)
                return true
            }
        })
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
}
