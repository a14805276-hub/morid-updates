package com.deniscerri.ytdl.util

import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import com.deniscerri.ytdl.R
import com.google.android.material.button.MaterialButton

/**
 * Morid: keeps the download tabs clean. Technical fields (title, author, container, format id,
 * folder, the chip grid) move under "אפשרויות נוספות", and a clear "cut a section" button is added.
 */
object MoridSheetUtil {
    // Quality (format card) and file type (container) stay on the page; the rest moves under "more options"
    private val advancedIds = listOf(
        R.id.title_textinput, R.id.author_textinput,
        R.id.outputPath, R.id.freespace, R.id.adjust
    )

    fun simplify(view: View, withFrame: Boolean = false) {
        val root = view.findViewById<View>(R.id.outputPath)?.parent as? LinearLayout ?: return
        if (root.findViewWithTag<View>("morid_more_btn") != null) return
        val advanced = advancedIds.mapNotNull { view.findViewById<View>(it) }.toMutableList()
        view.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.downloadContainer)?.hint = "סוג קובץ"
        val wasVisible = advanced.associateWith { it.visibility }
        advanced.forEach { it.visibility = View.GONE }

        val ctx = view.context
        val dp = ctx.resources.displayMetrics.density
        fun lp(top: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (56 * dp).toInt()).apply {
            setMargins((10 * dp).toInt(), (top * dp).toInt(), (10 * dp).toInt(), 0)
        }

        val cutBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "חיתוך קטע מהסרטון"
            setIconResource(R.drawable.ic_cut)
            cornerRadius = (14 * dp).toInt()
            tag = "morid_cut_btn"
            setOnClickListener { view.findViewById<View>(R.id.cut)?.performClick() }
        }
        val moreBtn = MaterialButton(ctx, null, android.R.attr.borderlessButtonStyle).apply {
            text = "אפשרויות נוספות"
            tag = "morid_more_btn"
            var open = false
            setOnClickListener {
                open = !open
                text = if (open) "הסתר אפשרויות נוספות" else "אפשרויות נוספות"
                advanced.forEach { v -> v.visibility = if (open) (wasVisible[v] ?: View.VISIBLE) else View.GONE }
            }
        }
        root.addView(cutBtn, lp(10))
        if (withFrame) {
            val frameBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "שמירת תמונה מהסרטון (עד 4K)"
                setIconResource(R.drawable.ic_image)
                cornerRadius = (14 * dp).toInt()
                tag = "morid_frame_btn"
                // the frame picker lives in the player sheet, under the cut controls
                setOnClickListener {
                    com.deniscerri.ytdl.ui.downloadcard.CutVideoBottomSheetDialog.openInFrameMode = true
                    view.findViewById<View>(R.id.cut)?.performClick()
                    // if the sheet did not open, the flag must not leak into the next cut
                    view.postDelayed({ com.deniscerri.ytdl.ui.downloadcard.CutVideoBottomSheetDialog.openInFrameMode = false }, 3000)
                }
            }
            root.addView(frameBtn, lp(8))
        }
        root.addView(moreBtn, lp(4))
    }
}
