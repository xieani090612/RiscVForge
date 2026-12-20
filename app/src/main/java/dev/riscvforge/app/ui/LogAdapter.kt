package dev.riscvforge.app.ui

import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/** 极简日志列表：等宽字体、自动着色错误行。 */
class LogAdapter : RecyclerView.Adapter<LogAdapter.VH>() {

    private var lines: List<String> = emptyList()

    fun submit(newLines: List<String>) {
        val old = lines.size
        lines = newLines
        if (newLines.size < old) {
            notifyDataSetChanged()
        } else if (newLines.size > old) {
            notifyItemRangeInserted(old, newLines.size - old)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val tv = TextView(parent.context).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setPadding(16, 2, 16, 2)
            setTextIsSelectable(true)
            gravity = Gravity.START
        }
        tv.layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        return VH(tv)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val line = lines[position]
        holder.tv.text = line
        holder.tv.setTextColor(when {
            line.contains("ERROR", true) || line.contains("error:", true) -> Color.parseColor("#FF6B6B")
            line.contains("WARN", true) -> Color.parseColor("#FFD166")
            line.startsWith("$") -> Color.parseColor("#7FB3D5")
            line.startsWith("---") -> Color.parseColor("#95A5A6")
            else -> Color.parseColor("#C8E6C9")
        })
    }

    override fun getItemCount(): Int = lines.size

    class VH(val tv: TextView) : RecyclerView.ViewHolder(tv)
}
