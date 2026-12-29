package dev.oryxisandroid

import android.content.Context
import android.graphics.Canvas
import android.graphics.Typeface
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.print.pdf.PrintedPdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.io.FileOutputStream
import java.io.IOException

/** Hand the recovery sheet to Android's print screen. No file is kept. */
fun printSheet(context: Context, title: String, lines: List<Pair<String, String>>, steps: String) {
    context.getSystemService(PrintManager::class.java).print(title, SheetPrinter(context, title, lines, steps), null)
}

private class SheetPrinter(
    private val context: Context,
    private val title: String,
    private val lines: List<Pair<String, String>>,
    private val steps: String,
) : PrintDocumentAdapter() {
    private var paper: PrintAttributes? = null

    override fun onLayout(
        old: PrintAttributes?,
        new: PrintAttributes,
        cancel: CancellationSignal?,
        callback: LayoutResultCallback,
        extras: Bundle?,
    ) {
        paper = new
        val info = PrintDocumentInfo.Builder(title)
            .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
            .setPageCount(1)
            .build()
        callback.onLayoutFinished(info, old != new)
    }

    override fun onWrite(
        pages: Array<out PageRange>?,
        to: ParcelFileDescriptor,
        cancel: CancellationSignal?,
        callback: WriteResultCallback,
    ) {
        val document = PrintedPdfDocument(context, paper ?: return callback.onWriteFailed(null))
        try {
            val page = document.startPage(0)
            drawSheet(page.canvas, title, lines, steps)
            document.finishPage(page)
            FileOutputStream(to.fileDescriptor).use(document::writeTo)
            callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
        } catch (e: IOException) {
            callback.onWriteFailed(e.message)
        } finally {
            document.close()
        }
    }
}

/** In points, 72 to an inch. */
internal fun drawSheet(canvas: Canvas, title: String, lines: List<Pair<String, String>>, steps: String) {
    val margin = 48f
    val width = (canvas.width - 2 * margin).toInt()
    canvas.translate(margin, margin)
    fun write(text: String, size: Float, face: Typeface, after: Float) {
        val paint = TextPaint().apply {
            isAntiAlias = true
            textSize = size
            typeface = face
        }
        val block = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .build()
        block.draw(canvas)
        canvas.translate(0f, block.height + after)
    }
    write(title, 20f, Typeface.DEFAULT_BOLD, 24f)
    lines.forEach { (name, value) ->
        write(name, 10f, Typeface.DEFAULT, 2f)
        write(value, 14f, Typeface.MONOSPACE, 14f)
    }
    write(steps, 11f, Typeface.DEFAULT, 0f)
}
