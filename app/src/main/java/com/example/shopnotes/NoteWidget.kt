package com.example.shopnotes

import android.content.Context
import android.content.Intent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider

// Below this width the widget is a 1x1 square and uses the stacked layout.
private val WIDE = 110.dp

class NoteWidget : GlanceAppWidget() {
    // Responsive: Glance draws the content once for each size listed here, and the
    // home screen picks whichever fits the space the user gave the widget.
    override val sizeMode = SizeMode.Responsive(setOf(DpSize(48.dp, 48.dp), DpSize(WIDE, 48.dp)))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val label = Prefs.label(context)
        provideContent {
            val white = TextStyle(color = ColorProvider(Color.White), fontSize = 16.sp)
            val plus = TextStyle(color = ColorProvider(Color.White), fontSize = 22.sp)
            val base = GlanceModifier.fillMaxSize()
                .background(ColorProvider(Color(0xFF2B2B2B)))
                .cornerRadius(16.dp)
                .clickable(actionStartActivity(Intent(context, QuickNoteActivity::class.java)))

            if (LocalSize.current.width < WIDE) {
                // 1x1: "+" on top, label underneath.
                Column(
                    base.padding(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("+", style = plus)
                    Text(label, style = white.copy(fontSize = 11.sp), maxLines = 1)
                }
            } else {
                // Stretched wider: the original label ... + row.
                Row(base.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(label, style = white)
                    Spacer(GlanceModifier.defaultWeight())
                    Text("+", style = plus)
                }
            }
        }
    }
}

class NoteWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = NoteWidget()
}
