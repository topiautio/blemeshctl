package io.github.topiautio.blemeshctl

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import io.github.topiautio.blemeshctl.automation.AutomationHub
import io.github.topiautio.blemeshctl.control.AndroidBluetoothAccess
import io.github.topiautio.blemeshctl.control.ControlState
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.control.QuickCommand
import io.github.topiautio.blemeshctl.timer.ResourceTextSource
import io.github.topiautio.blemeshctl.timer.TimerHub
import io.github.topiautio.blemeshctl.timer.TimerRecord
import io.github.topiautio.blemeshctl.ui.AutomationsActivity
import io.github.topiautio.blemeshctl.ui.BaseActivity
import io.github.topiautio.blemeshctl.ui.ControlTexts
import io.github.topiautio.blemeshctl.ui.LibraryDialogs
import io.github.topiautio.blemeshctl.ui.SettingsActivity
import io.github.topiautio.blemeshctl.ui.TargetActivity
import java.util.Locale

/**
 * The home screen: every group and light as a card whose buttons switch it on or off at once,
 * and the way to Automaatiot. A card's other controls are on its own screen.
 *
 * Cards show the connection and what this session sent last, never a light's physical state.
 */
class MainActivity : BaseActivity() {
    private val registry = TimerHub.coordinator.registry
    private lateinit var texts: ControlTexts
    private lateinit var dialogs: LibraryDialogs
    private lateinit var groupList: LinearLayout
    private lateinit var lightList: LinearLayout
    private lateinit var emptyLights: View
    private lateinit var emptyScanButton: Button
    private lateinit var bluetoothBanner: View
    private lateinit var bluetoothBannerText: TextView
    private lateinit var grantPermissionButton: View
    private lateinit var automationsSubtitle: TextView
    private val cards = LinkedHashMap<String, Card>()

    // The service reports progress from its own threads.
    private val timerListener: (List<TimerRecord>) -> Unit = { records -> runOnUiThread { renderAutomationsSubtitle(records) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        texts = ControlTexts(ResourceTextSource(this))
        dialogs = LibraryDialogs(this, controller)
        groupList = findViewById(R.id.groupList)
        lightList = findViewById(R.id.lightList)
        emptyLights = findViewById(R.id.emptyLights)
        emptyScanButton = findViewById(R.id.emptyScanButton)
        bluetoothBanner = findViewById(R.id.bluetoothBanner)
        bluetoothBannerText = findViewById(R.id.bluetoothBannerText)
        grantPermissionButton = findViewById(R.id.grantPermissionButton)
        automationsSubtitle = findViewById(R.id.automationsSubtitle)

        findViewById<View>(R.id.scanButton).setOnClickListener { scan() }
        emptyScanButton.setOnClickListener { scan() }
        findViewById<View>(R.id.settingsButton).setOnClickListener { startActivity(SettingsActivity.intent(this)) }
        findViewById<View>(R.id.newGroupButton).setOnClickListener { dialogs.editGroup(null) }
        grantPermissionButton.setOnClickListener { requestBluetoothPermission() }
        findViewById<View>(R.id.automationsEntry).setOnClickListener { startActivity(AutomationsActivity.intent(this)) }

        // A recreated screen, or one reopened from the recent apps, already acted on its request.
        val fromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (savedInstanceState == null && !fromHistory) openRequested(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openRequested(intent)
    }

    override fun onStart() {
        super.onStart()
        // Stopping the app by force cancels the automations' alarm; opening it sets the alarm again.
        AutomationHub.refresh(this)
        registry.addListener(timerListener)
        renderAutomationsSubtitle(registry.list())
        renderBluetoothBanner()
        controller.onScreenShown()
    }

    override fun onStop() {
        registry.removeListener(timerListener)
        super.onStop()
    }

    override fun onBluetoothReady() {
        renderBluetoothBanner()
        controller.onScreenShown()
    }

    override fun render(state: ControlState) {
        super.render(state)
        val targets = state.groups.map { ControlTarget.Group(it.name) } + state.lights.map { ControlTarget.Light(it.address) }
        // Cards are made again only when the list changes, so a status update does not rebuild them.
        if (targets.map { it.key } != cards.keys.toList()) rebuildCards(targets)
        for (card in cards.values) card.bind(state)
        emptyLights.visibility = if (state.lights.isEmpty()) View.VISIBLE else View.GONE
        emptyScanButton.isEnabled = !state.busy
    }

    private fun rebuildCards(targets: List<ControlTarget>) {
        groupList.removeAllViews()
        lightList.removeAllViews()
        cards.clear()
        for (target in targets) {
            val list = if (target is ControlTarget.Group) groupList else lightList
            val card = Card(target, list)
            list.addView(card.view)
            cards[target.key] = card
        }
    }

    private fun renderBluetoothBanner() {
        val noAdapter = !controller.state.hasAdapter
        val noPermission = !AndroidBluetoothAccess.hasPermission(this)
        bluetoothBanner.visibility = if (noAdapter || noPermission) View.VISIBLE else View.GONE
        bluetoothBannerText.setText(if (noAdapter) R.string.bluetooth_no_adapter else R.string.bluetooth_permission_banner)
        // A permission does not help without an adapter.
        grantPermissionButton.visibility = if (!noAdapter && noPermission) View.VISIBLE else View.GONE
    }

    /** How many automations are on and how many timers are running, or what Automaatiot holds. */
    private fun renderAutomationsSubtitle(records: List<TimerRecord>) {
        val enabled = AutomationHub.book(this).list().count { it.enabled }
        val active = records.count { it.state.isActive }
        val parts = buildList {
            if (enabled > 0) add(resources.getQuantityString(R.plurals.automations_enabled, enabled, enabled))
            if (active > 0) add(resources.getQuantityString(R.plurals.automations_active, active, active))
        }
        automationsSubtitle.text = if (parts.isEmpty()) getString(R.string.automations_subtitle_none) else parts.joinToString(" · ")
    }

    private fun scan() {
        if (!readyToSend()) return
        controller.scan()
    }

    private fun send(target: ControlTarget, command: QuickCommand) {
        if (!readyToSend(target)) return
        controller.send(target, command)
    }

    /** Open what the intent asks for: Automaatiot, when the timer notification was tapped. */
    private fun openRequested(request: Intent) {
        if (!request.getBooleanExtra(EXTRA_OPEN_AUTOMATIONS, false)) return
        request.removeExtra(EXTRA_OPEN_AUTOMATIONS)
        startActivity(AutomationsActivity.intent(this))
    }

    /** One light or group on the home screen. */
    private inner class Card(private val target: ControlTarget, parent: LinearLayout) {
        val view: View = layoutInflater.inflate(R.layout.item_target_card, parent, false)
        private val name: TextView = view.findViewById(R.id.cardName)
        private val meta: TextView = view.findViewById(R.id.cardMeta)
        private val sentRow: View = view.findViewById(R.id.cardSentRow)
        private val sentSwatch: View = view.findViewById(R.id.cardSwatch)
        private val sentText: TextView = view.findViewById(R.id.cardSent)
        private val onButton: Button = view.findViewById(R.id.cardOn)
        private val offButton: Button = view.findViewById(R.id.cardOff)
        private var swatchRgb: Int? = null

        init {
            // The header's ripple would otherwise spill over the rounded corners.
            view.clipToOutline = true
            view.findViewById<View>(R.id.cardIcon).visibility = if (target is ControlTarget.Group) View.VISIBLE else View.GONE
            view.findViewById<View>(R.id.cardHeader).setOnClickListener {
                startActivity(TargetActivity.intent(this@MainActivity, target))
            }
            onButton.setOnClickListener { send(target, QuickCommand.On) }
            offButton.setOnClickListener { send(target, QuickCommand.Off) }
        }

        fun bind(state: ControlState) {
            val label = when (target) {
                is ControlTarget.Light -> {
                    val address = target.address.uppercase(Locale.ROOT)
                    val status = state.linkStatus(address)
                    val line = texts.lightMeta(status, address, named = controller.alias(address) != null)
                    update(meta, toned(texts.linkStatus(status), line, texts.tone(status)))
                    controller.displayName(address)
                }
                is ControlTarget.Group -> {
                    // The list is rebuilt when a group goes, so it is found unless that is pending.
                    val group = state.group(target.name) ?: return
                    val link = state.groupLink(group)
                    update(meta, toned(texts.groupLink(link), texts.groupMeta(group.members.size, link), texts.tone(link)))
                    group.name
                }
            }
            update(name, label)
            onButton.contentDescription = getString(R.string.quick_on_description, label)
            offButton.contentDescription = getString(R.string.quick_off_description, label)

            val sent = state.sent(target)
            sentRow.visibility = if (sent != null) View.VISIBLE else View.GONE
            if (sent != null) update(sentText, texts.sent(sent))
            val rgb = sent?.rgb
            sentSwatch.visibility = if (rgb != null) View.VISIBLE else View.GONE
            if (rgb != null && rgb != swatchRgb) sentSwatch.background = swatch(rgb, 6)
            swatchRgb = rgb

            val locked = state.isLockedFor(target)
            onButton.isEnabled = !locked
            offButton.isEnabled = !locked
        }

        /** Status updates come often; leave a text alone when it has not changed. */
        private fun update(view: TextView, text: CharSequence) {
            if (view.text.toString() != text.toString()) view.text = text
        }
    }

    companion object {
        private const val EXTRA_OPEN_AUTOMATIONS = "io.github.topiautio.blemeshctl.extra.OPEN_AUTOMATIONS"

        /** The home screen with Automaatiot open on top, for the timer notification. */
        fun automationsIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_OPEN_AUTOMATIONS, true)
    }
}
