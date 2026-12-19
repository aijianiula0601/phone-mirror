package com.phonemirror.app.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.phonemirror.app.R
import com.phonemirror.app.privacy.BankGuard
import com.phonemirror.app.privacy.ShareStore
import com.phonemirror.app.util.AppLog

/**
 * 选择这次要共享给电脑的应用。
 * 功能：列出手机上能打开的应用，可以勾多个，可以搜索，也可以按名字首字母快速跳到某一段。
 * 注意：银行相关应用不会出现在列表里。至少勾一个才能继续。
 */
class AppPickActivity : AppCompatActivity() {
    private val allApps = mutableListOf<PickApp>()
    private val shownApps = mutableListOf<PickApp>()
    private val checked = linkedSetOf<String>()
    private lateinit var list: ListView
    private lateinit var letterBar: LinearLayout
    private lateinit var adapter: PickAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_app_pick)
        loadApps()
        val remembered = ShareStore.load(this)
        checked.addAll(allApps.map { it.packageName }.filter { it in remembered })
        list = findViewById(R.id.appList)
        letterBar = findViewById(R.id.letterBar)
        adapter = PickAdapter()
        list.adapter = adapter
        findViewById<MaterialButton>(R.id.confirmButton).setOnClickListener { confirm() }
        findViewById<EditText>(R.id.searchText).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                showApps(s?.toString().orEmpty())
            }
        })
        showApps("")
        AppLog.info("------------- 打开共享应用选择，共 ${allApps.size} 个 -------------")
    }

    /** 读出能从桌面打开的应用，去掉手镜自己和银行相关应用，按拼音或英文排好。 */
    private fun loadApps() {
        val pm = packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val found = pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL)
        val unique = linkedMapOf<String, String>()
        for (info in found) {
            val packageName = info.activityInfo?.packageName ?: continue
            if (packageName == this.packageName) continue
            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty().ifBlank { packageName }
            if (BankGuard.looksLikeBank(packageName, label)) continue
            unique[packageName] = label
        }
        allApps.clear()
        allApps.addAll(
            unique.map { PickApp(it.key, it.value, AppNameIndex.letter(it.value), AppNameIndex.sortKey(it.value)) }
                .sortedWith(compareBy({ it.letter == '#' }, { it.letter }, { it.sortKey }, { it.label })),
        )
    }

    /**
     * 按搜索词刷新列表和右侧字母。
     * 参数 query 是搜索框里的字。空的就显示全部。
     */
    private fun showApps(query: String) {
        shownApps.clear()
        shownApps.addAll(allApps.filter { AppNameIndex.matches(it.label, query) })
        adapter.notifyDataSetChanged()
        fillLetters()
        AppLog.info("搜索「${query.trim()}」后剩下 ${shownApps.size} 个应用")
    }

    /** 按当前列表里实际有的首字母，重画右侧那一列。没有应用的字母不显示。 */
    private fun fillLetters() {
        letterBar.removeAllViews()
        val letters = shownApps.map { it.letter }.distinct()
        for (letter in letters) {
            val item = TextView(this)
            item.text = letter.toString()
            item.gravity = Gravity.CENTER
            item.setTextColor(getColor(R.color.ok))
            item.textSize = 11f
            item.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            letterBar.addView(item)
        }
        letterBar.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_MOVE) {
                jumpToLetter(event.y)
            }
            true
        }
    }

    /**
     * 手指点在右侧字母条的某个高度，就滚到对应字母的第一个应用。
     * 参数 y 是相对字母条顶部的位置。
     */
    private fun jumpToLetter(y: Float) {
        if (letterBar.height <= 0 || letterBar.childCount == 0) return
        val index = ((y / letterBar.height) * letterBar.childCount).toInt()
            .coerceIn(0, letterBar.childCount - 1)
        val letter = (letterBar.getChildAt(index) as TextView).text.firstOrNull() ?: return
        val position = shownApps.indexOfFirst { it.letter == letter }
        if (position >= 0) list.setSelection(position)
    }

    /** 至少勾一个应用，记下选择，把包名交回首页。 */
    private fun confirm() {
        if (checked.isEmpty()) {
            AppLog.info("还没勾选要共享的应用")
            Toast.makeText(this, getString(R.string.pick_empty), Toast.LENGTH_SHORT).show()
            return
        }
        ShareStore.save(this, checked)
        AppLog.info("------------- 已选择共享 ${checked.size} 个应用 -------------")
        setResult(RESULT_OK, Intent().putStringArrayListExtra(EXTRA_PACKAGES, ArrayList(checked)))
        finish()
    }

    /** 列表里的一项：包名、名字、首字母和排序用的拼音。 */
    private data class PickApp(
        val packageName: String,
        val label: String,
        val letter: Char,
        val sortKey: String,
    )

    /** 把当前显示的应用画成可勾选的一行。搜索之后只画剩下的那些。 */
    private inner class PickAdapter : ArrayAdapter<PickApp>(this, R.layout.item_app_pick, shownApps) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: layoutInflater.inflate(R.layout.item_app_pick, parent, false)
            val item = shownApps[position]
            val box = view.findViewById<CheckBox>(R.id.appCheck)
            box.setOnCheckedChangeListener(null)
            box.text = item.label
            box.isChecked = item.packageName in checked
            box.setOnCheckedChangeListener { _, isChecked ->
                if (isChecked) checked.add(item.packageName) else checked.remove(item.packageName)
            }
            return view
        }
    }

    companion object {
        const val EXTRA_PACKAGES = "packages"
    }
}
