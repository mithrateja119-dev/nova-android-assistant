package com.skyagent

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Debug-only deterministic automation target Activity.
 *
 * Exposes predictable Android Views with stable resource IDs:
 * - com.skyagent:id/search_button  (Button: "Search")
 * - com.skyagent:id/query_input    (EditText, revealed when Search is tapped)
 * - com.skyagent:id/submit_button  (Button: "Submit")
 * - com.skyagent:id/result_text    (TextView displaying submitted text)
 *
 * Declared exclusively in app/src/debug/AndroidManifest.xml.
 */
class AutomationTargetActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val dp = resources.displayMetrics.density
        val pad = (24 * dp).toInt()
        val gap = (16 * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad * 2, pad, pad)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val heading = TextView(this).apply {
            text = "Nova Controlled Automation Target"
            textSize = 20f
            contentDescription = "Nova Controlled Automation Target"
        }

        val searchButton = Button(this).apply {
            id = R.id.search_button
            text = "Search"
            contentDescription = "Search"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = gap }
        }

        val inputContainer = LinearLayout(this).apply {
            id = R.id.input_container
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = gap }
        }

        val queryInput = EditText(this).apply {
            id = R.id.query_input
            hint = "Enter search query"
            contentDescription = "Search query input"
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val submitButton = Button(this).apply {
            id = R.id.submit_button
            text = "Submit"
            contentDescription = "Submit"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = gap / 2 }
        }

        val resultText = TextView(this).apply {
            id = R.id.result_text
            text = "Result: (none)"
            textSize = 18f
            contentDescription = "Submitted result"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = gap * 2 }
        }

        val applySubmit = {
            val query = queryInput.text?.toString()?.trim().orEmpty()
            resultText.text = if (query.isNotEmpty()) {
                "Result: $query"
            } else {
                "Result: (empty)"
            }
            queryInput.clearFocus()
        }

        searchButton.setOnClickListener {
            inputContainer.visibility = View.VISIBLE
            queryInput.requestFocus()
        }

        submitButton.setOnClickListener {
            applySubmit()
        }

        queryInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                applySubmit()
                true
            } else {
                false
            }
        }

        inputContainer.addView(queryInput)
        inputContainer.addView(submitButton)

        root.addView(heading)
        root.addView(searchButton)
        root.addView(inputContainer)
        root.addView(resultText)

        setContentView(root)
    }
}
