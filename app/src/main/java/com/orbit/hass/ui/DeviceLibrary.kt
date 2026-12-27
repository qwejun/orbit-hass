package com.orbit.hass.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import com.orbit.hass.data.*

/** 800 px dial: content stays inside the central chords. Rows are recycled by ListView. */
class DeviceLibrary(context: Context, private val repo: HassRepository) : LinearLayout(context) {
    private val blue = 0xFF76CCFF.toInt()
    private val white = 0xFFE8F1FF.toInt()
    private val muted = 0xFF9FB1C6.toInt()
    private var pinned = false
    private var selected: String? = null
    private var lastSource: List<String>? = null
    private var sorted = emptyList<String>()
    private var snapshot = emptyMap<String, HassState>()
    private var rows = emptyList<String>()
    private var options = emptyList<DeviceCatalog.Action>()
    private var fromDial = false
    private val list = ListView(context)
    var onVisibilityChanged: (() -> Unit)? = null
    var onTyping: (() -> Unit)? = null
    fun dismissForStandby() {
        if (visibility == VISIBLE) {
            hideKeyboard()
            visibility = GONE
            onVisibilityChanged?.invoke()
        }
    }
    private val query = EditText(context)
    private var lastRooms: Rooms? = null
    private val types = Choices("全部类型")
    private val areas = Choices("全部房间")
    private var anchor: String? = null
    private var anchorY = 0
    private data class Target(val id: String, val action: DeviceCatalog.Action? = null)
    private var pressed: Target? = null

    private fun target(position: Int): Target? {
        val id = selected ?: return rows.getOrNull(position)?.let { Target(it) }
        val action = options.getOrNull(position) ?: return null
        return Target(id, action)
    }

    private inner class Choices(private val all: String) {
        val strip = HorizontalScrollView(context)
        private val filters = LinearLayout(context)
        var value: String? = null
            private set
        private var options = emptyMap<String, String>()
        init {
            strip.addView(filters)
            strip.isHorizontalScrollBarEnabled = false
            strip.visibility = GONE
        }
        fun reset() {
            value = null
            highlight()
            strip.scrollTo(0, 0)
        }
        fun update(next: Map<String, String>) {
            strip.visibility = if (next.isEmpty()) GONE else VISIBLE
            if (next == options) return
            options = next
            if (value !in next) reset()
            filters.removeAllViews()
            fun chip(key: String?, title: String) {
                filters.addView(label(20f).apply {
                    text = title
                    tag = key
                    maxWidth = 240
                    setPadding(20, 0, 20, 0)
                    setOnClickListener {
                        value = key
                        highlight()
                        hideKeyboard()
                        refresh()
                        list.setSelection(0)
                    }
                }, LayoutParams(-2, 50).apply { marginEnd = 8 })
            }
            chip(null, all)
            for ((key, title) in next) chip(key, title)
            highlight()
        }
        private fun highlight() {
            for (i in 0 until filters.childCount) {
                val chip = filters.getChildAt(i) as TextView
                val active = chip.tag == value
                chip.isSelected = active
                chip.setTextColor(if (active) 0xFF07131F.toInt() else white)
                chip.background = GradientDrawable().apply {
                    cornerRadius = 25f
                    setColor(if (active) blue else 0xFF172332.toInt())
                }
            }
        }
    }

    private fun label(size: Float) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
        setTextColor(white)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val header = label(25f)
    private val detail = label(19f)
    private val bar = LinearLayout(context)
    private val adapter = object : BaseAdapter() {
        override fun getCount() = if (selected == null) rows.size else options.size
        override fun getItem(position: Int): Any = if (selected == null) rows[position] else options[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val box = convertView as? LinearLayout ?: LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                layoutParams = AbsListView.LayoutParams(-1, 82)
                addView(label(23f), LayoutParams(-1, 39))
                addView(label(19f).apply { setTextColor(muted) }, LayoutParams(-1, 30))
            }
            box.tag = target(position)
            val title = box.getChildAt(0) as TextView
            val sub = box.getChildAt(1) as TextView
            if (selected == null) {
                val id = rows[position]
                val s = snapshot[id]
                val star = id in repo.bindings.value.favorites
                title.text = (if (star) "★  " else "") + repo.bindings.value.name(id, s)
                val on = repo.connection.value.kind == ConnKind.CONNECTED && DeviceCatalog.active(s)
                val ink = if (s?.domain == "light") 0xFFFFD37A.toInt() else 0xFF77E8BF.toInt()
                title.setTextColor(if (on) ink else if (star) blue else white)
                sub.setTextColor(if (on) ink else 0xFFBACADD.toInt())
                box.setBackgroundColor(if (on) (ink and 0x00FFFFFF) or 0x21000000 else 0)
                sub.text = (repo.rooms.value[id]?.name?.plus("  ·  ") ?: "") + DeviceCatalog.type(id) + "  ·  " + if (repo.connection.value.kind == ConnKind.CONNECTED) DeviceCatalog.status(s) else "未连接"
            } else {
                box.setBackgroundColor(0)
                sub.setTextColor(muted)
                title.text = options[position].label
                title.setTextColor(blue)
                sub.text = "轻点执行"
            }
            return box
        }
    }

    init {
        orientation = VERTICAL
        visibility = GONE
        gravity = Gravity.CENTER_HORIZONTAL
        isClickable = true
        setBackgroundColor(0xFF0B121D.toInt())
        setPadding(0, 78, 0, 98)
        addView(header, LayoutParams(420, 48))
        addView(bar, LayoutParams(488, 62))
        isFocusableInTouchMode = true
        query.apply {
            hint = "搜房间、名称、类型或实体 ID"
            setHintTextColor(muted)
            setTextColor(white)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 21f)
            setSingleLine()
            gravity = Gravity.CENTER
            doAfterTextChanged { onTyping?.invoke(); refresh(); list.setSelection(0) }
        }
        addView(query, LayoutParams(490, 66))
        addView(areas.strip, LayoutParams(558, 56))
        addView(types.strip, LayoutParams(558, 56))
        addView(detail, LayoutParams(520, 42))
        list.adapter = adapter
        list.dividerHeight = 1
        // A WebSocket update can reorder rows or change a switch action during a touch.
        list.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val index = list.pointToPosition(event.x.toInt(), event.y.toInt())
                    pressed = list.getChildAt(index - list.firstVisiblePosition)?.tag as? Target
                }
                MotionEvent.ACTION_CANCEL -> pressed = null
            }
            false
        }
        list.setOnItemClickListener { _, view, position, _ ->
            val current = target(position) ?: return@setOnItemClickListener
            val down = pressed
            pressed = null
            if (view.tag != current || (down != null && down != current) || (list.isInTouchMode && down == null)) return@setOnItemClickListener
            val id = selected
            if (id == null) {
                val next = rows.getOrNull(position) ?: return@setOnItemClickListener
                hideKeyboard()
                anchor = rows.getOrNull(list.firstVisiblePosition)
                anchorY = list.getChildAt(0)?.top ?: 0
                selected = next
                rebuild()
            } else {
                val action = options.getOrNull(position) ?: return@setOnItemClickListener
                val state = repo.states.value[id] ?: return@setOnItemClickListener
                if (repo.connection.value.kind == ConnKind.CONNECTED && action in DeviceCatalog.actions(state))
                    repo.callService(state.domain, action.service, id, action.data)
            }
        }
        addView(list, LayoutParams(488, 0, 1f))
    }

    private fun hideKeyboard() {
        requestFocus()
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(windowToken, 0)
    }
    private fun button(name: String, run: () -> Unit) {
        bar.addView(label(21f).apply {
            text = name
            setTextColor(blue)
            background = GradientDrawable().apply {
                cornerRadius = 28f
                setColor(0xFF1A2C40.toInt())
            }
            setOnClickListener { run() }
        }, LayoutParams(0, -1, 1f).apply { setMargins(4, 3, 4, 3) })
    }

    fun open(id: String?) {
        anchor = null
        types.reset()
        areas.reset()
        fromDial = id != null
        selected = id
        pinned = repo.bindings.value.favorites.isNotEmpty()
        query.setText("")
        visibility = VISIBLE
        onVisibilityChanged?.invoke()
        requestFocus()
        rebuild()
    }

    fun back(): Boolean {
        if (visibility != VISIBLE) return false
        hideKeyboard()
        if (selected != null && !fromDial) {
            selected = null
            rebuild()
        } else {
            visibility = GONE
            onVisibilityChanged?.invoke()
        }
        return true
    }

    private fun rebuild() {
        bar.removeAllViews()
        button("返回") { back() }
        val id = selected
        query.visibility = if (id == null) VISIBLE else GONE
        types.strip.visibility = GONE
        areas.strip.visibility = GONE
        if (id == null) {
            button(if (pinned) "全部设备" else "我的收藏") {
                pinned = !pinned
                types.reset()
                areas.reset()
                query.setText("")
                rebuild()
            }
            button("刷新") { repo.refreshLibrary() }
        } else {
            val index = repo.bindings.value.favorites.indexOf(id)
            fun change(first: Boolean) {
                val b = repo.bindings.value
                val updated = b.favorites.toMutableList()
                if (first) { updated.remove(id); updated.add(0, id) }
                else if (!updated.remove(id)) updated.add(id)
                repo.updateBindings(b.copy(favorites = updated))
                rebuild()
            }
            button(if (index < 0) "收藏" else "取消收藏") { change(false) }
            if (index > 0) button("置顶") { change(true) }
        }
        refresh()
        val index = if (id == null) anchor?.let { rows.indexOf(it) } ?: -1 else -1
        if (index >= 0) list.setSelectionFromTop(index, anchorY) else list.setSelection(0)
        if (id == null) anchor = null
    }

    fun refresh() {
        if (visibility != VISIBLE) return
        val states = repo.states.value
        val id = selected
        val online = repo.connection.value.kind == ConnKind.CONNECTED
        val prefix = if (online) "" else "未连接 · "
        if (id == null) {
            if (snapshot !== states && (snapshot.keys != states.keys || sorted.isEmpty()))
                sorted = states.keys.sortedWith(compareBy({ DeviceCatalog.type(it) }, { it }))
            val source = if (pinned) repo.bindings.value.favorites else sorted
            val rooms = repo.rooms.value
            if (source !== lastSource || rooms !== lastRooms) {
                val keys = source.mapTo(linkedSetOf()) { it.substringBefore('.') }
                val kinds = DeviceCatalog.names.keys.filter { it in keys } + (keys - DeviceCatalog.names.keys).sorted()
                types.update(kinds.associateWith { DeviceCatalog.names[it] ?: it })
                val shown = source.mapNotNull { rooms[it] }.distinctBy { it.id }.sortedBy { it.name }
                val labels = shown.associateTo(linkedMapOf()) { it.id to it.name }
                if (labels.isNotEmpty() && source.any { it !in rooms }) labels[""] = "未分区"
                areas.update(labels)
                lastSource = source
                lastRooms = rooms
            } else {
                types.strip.visibility = if (source.isEmpty()) GONE else VISIBLE
                areas.strip.visibility = if (rooms.isEmpty() || source.none { it in rooms }) GONE else VISIBLE
            }
            val key = query.text.toString()
            rows = DeviceCatalog.filter(source, states, repo.bindings.value.aliases, types.value, key, rooms, areas.value)
            header.text = (if (pinned) "我的收藏" else "全部设备") + " · " + rows.size
            detail.text = prefix + when {
                rows.isNotEmpty() -> "点选查看状态、控制或收藏"
                key.isNotBlank() || types.value != null || areas.value != null -> "无匹配，请调整房间、类型或关键词"
                pinned -> "切换到全部设备添加收藏"
                else -> "未找到实体，请刷新或检查配置"
            }
        } else {
            val s = states[id]
            header.text = repo.bindings.value.name(id, s)
            options = if (online && s != null) DeviceCatalog.actions(s) else emptyList()
            detail.text = prefix + DeviceCatalog.status(s) + (if (options.isEmpty()) " · 只读" else "") + " · " + id
        }
        if (id == null) snapshot = states
        adapter.notifyDataSetChanged()
    }
}
