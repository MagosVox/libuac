// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.example

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A small host app: pick the attached USB DAC, ask for permission, plan a playback of a generated
 * tone, run the clock sequence, open the stream and play. It exists to show the call order and the
 * counters; it is not a player.
 */
public class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private val poller = Executors.newSingleThreadScheduledExecutor { Thread(it, "libuac-counters") }
    private val permissionAction = "io.github.magosvox.libuac.example.USB_PERMISSION"

    private lateinit var usb: UsbManager
    private var devices: List<UsbDevice> = emptyList()
    private var player: PlayerController? = null

    private lateinit var deviceSpinner: Spinner
    private lateinit var modeSpinner: Spinner
    private lateinit var connectButton: Button
    private lateinit var playButton: Button
    private lateinit var endButton: Button
    private lateinit var pauseButton: Button
    private lateinit var resumeButton: Button
    private lateinit var seekButton: Button
    private lateinit var sequenceButton: Button
    private lateinit var volumeBar: SeekBar
    private lateinit var volumeLabel: TextView
    private lateinit var status: TextView
    private lateinit var counters: TextView
    private lateinit var logView: TextView
    private val logLines = ArrayDeque<String>()

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != permissionAction) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            log(if (granted) "USB permission granted" else "USB permission refused")
            if (granted) connectSelected()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        val filter = IntentFilter(permissionAction)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(permissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(permissionReceiver, filter)
        }
        setContentView(buildLayout())
        refreshDevices()
        poller.scheduleWithFixedDelay({ pollCounters() }, 500, 500, TimeUnit.MILLISECONDS)
        refreshButtons()
    }

    override fun onDestroy() {
        poller.shutdownNow()
        unregisterReceiver(permissionReceiver)
        player?.shutdown()
        super.onDestroy()
    }

    // ---- layout -----------------------------------------------------------------------------

    private fun buildLayout(): View {
        val pad = (8 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        deviceSpinner = Spinner(this)
        connectButton = Button(this).apply {
            text = "Connect and ask for permission"
            setOnClickListener { requestPermissionForSelected() }
        }
        modeSpinner = Spinner(this).apply {
            adapter = spinnerAdapter(Mode.values().map { it.label })
        }
        playButton = Button(this).apply {
            setOnClickListener { onStartClicked() }
        }
        endButton = Button(this).apply {
            text = "End content (flush, idle tail, close, free)"
            setOnClickListener { player?.submit { player?.end() } }
        }
        pauseButton = Button(this).apply {
            text = "Pause (idle fill, shown in the counters)"
            setOnClickListener { player?.let { p -> p.submit { p.pause() } } }
        }
        resumeButton = Button(this).apply {
            text = "Resume"
            setOnClickListener { player?.let { p -> p.submit { p.resume() } } }
        }
        seekButton = Button(this).apply {
            text = "Seek to 3 s (flush, reposition)"
            setOnClickListener { player?.let { p -> p.submit { p.seek(3) } } }
        }
        sequenceButton = Button(this).apply {
            text = "Run sequence: open, start, pause, resume, end (flush, idle tail, close, free)"
            setOnClickListener {
                val p = player ?: return@setOnClickListener
                val mode = selectedMode()
                p.submit { p.runSequence(mode) }
            }
        }
        volumeLabel = TextView(this).apply { text = "Volume: no device" }
        volumeBar = SeekBar(this).apply {
            max = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) = updateVolumeLabel(progress)
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = applyVolume(bar.progress)
            })
        }
        status = TextView(this)
        counters = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 11f }
        logView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 11f }

        listOf(deviceSpinner, connectButton, modeSpinner, playButton, pauseButton, resumeButton, seekButton, endButton, sequenceButton,
            volumeLabel, volumeBar, status, counters, logView).forEach { root.addView(it) }
        return ScrollView(this).apply {
            addView(root)
            // Edge-to-edge is enforced at targetSdk 35: keep the content clear of the system bars and the display
            // cutout; the window's top inset already covers the action bar.
            setOnApplyWindowInsetsListener { _, insets ->
                val bars: IntArray = if (Build.VERSION.SDK_INT >= 30) {
                    val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    intArrayOf(i.left, i.top, i.right, i.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    intArrayOf(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                }
                root.setPadding(pad + bars[0], pad + bars[1], pad + bars[2], pad + bars[3])
                insets
            }
        }
    }

    private fun selectedMode(): Mode = Mode.values()[modeSpinner.selectedItemPosition]

    // ---- devices and permission --------------------------------------------------------------

    private fun refreshDevices() {
        devices = usb.deviceList.values.filter { d ->
            (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_AUDIO }
        }
        deviceSpinner.adapter = spinnerAdapter(
            devices.ifEmpty { null }?.map { "${it.productName ?: it.deviceName} (${it.vendorId.toString(16)}:${it.productId.toString(16)})" }
                ?: listOf("No USB audio device attached"))
    }

    /** The selected item is drawn with the spinner item layout, the open list with the dropdown layout. */
    private fun spinnerAdapter(items: List<String>): ArrayAdapter<String> =
        ArrayAdapter(this, android.R.layout.simple_spinner_item, items).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    private fun requestPermissionForSelected() {
        refreshDevices()
        val device = devices.getOrNull(deviceSpinner.selectedItemPosition) ?: return
        if (usb.hasPermission(device)) {
            connectSelected()
            return
        }
        // The system fills the result into this intent, so it must be mutable; it is explicit to this package.
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val intent = Intent(permissionAction).setPackage(packageName)
        usb.requestPermission(device, PendingIntent.getBroadcast(this, 0, intent, flags))
    }

    /**
     * Connects to the selected device. A controller already streaming is ended first and its claim and
     * connection are released before the new connection is opened, so the new open does not race the old claim.
     */
    private fun connectSelected() {
        val device = devices.getOrNull(deviceSpinner.selectedItemPosition) ?: return
        val old = player
        player = null
        refreshButtons()
        Thread({
            old?.shutdownAndWait()
            ui.post { connectTo(device) }
        }, "libuac-connect").start()
    }

    private fun connectTo(device: UsbDevice) {
        val connection = usb.openDevice(device)
        if (connection == null) {
            log("openDevice returned null")
            return
        }
        val p = PlayerController(device, connection, ::log, ::refreshButtons)
        player = p
        log("connected to ${device.deviceName}")
        val mode = selectedMode()
        p.submit {
            val plan = p.plan(mode)
            ui.post { onPlanned(p, plan != null) }
        }
    }

    private fun onPlanned(p: PlayerController, ok: Boolean) {
        val range = p.volumeRange
        volumeBar.isEnabled = range != null
        volumeLabel.text = if (range != null) "Volume: ${range.usableMinDb} to ${range.maxDb} dB, step ${range.resDb}" else "Volume: this device offers no usable volume control"
        status.text = if (ok) "Planned. Press Start." else "No plan for this mode; see the log."
        refreshButtons()
    }

    // ---- actions ----------------------------------------------------------------------------

    private fun onStartClicked() {
        val p = player ?: return
        val mode = selectedMode()
        p.submit {
            if (p.open(mode)) p.start()
        }
    }

    private fun updateVolumeLabel(progress: Int) {
        val range = player?.volumeRange ?: return
        volumeLabel.text = "Volume: %.1f dB".format(volumeDb(progress, range.usableMinDb, range.maxDb))
    }

    private fun applyVolume(progress: Int) {
        val p = player ?: return
        val range = p.volumeRange ?: return
        val db = volumeDb(progress, range.usableMinDb, range.maxDb)
        p.submit { p.setVolumeDb(db) }
    }

    private fun volumeDb(progress: Int, min: Float, max: Float): Float = min + (max - min) * progress / 100f

    // ---- display ----------------------------------------------------------------------------

    private fun refreshButtons() {
        ui.post {
            val p = player
            val open = p?.isOpen == true
            playButton.text = "Start"
            playButton.isEnabled = p != null && !open
            pauseButton.isEnabled = p?.started == true && !p.paused
            resumeButton.isEnabled = p?.started == true && p.paused
            seekButton.isEnabled = p?.started == true
            endButton.isEnabled = open
            sequenceButton.isEnabled = p != null && !open
            modeSpinner.isEnabled = !open
            when {
                p?.started == true -> status.text = if (p.paused) "Paused" else "Playing"
                p?.ended == true -> status.text = "Ended. Press Start."
            }
        }
    }

    private fun pollCounters() {
        val s = player?.stream ?: return
        val text = try {
            val c = s.counters()
            val flag = if (c.planFailed) "PLAN FAILURE: packetClamps > 0\n" else ""
            "worker tid ${s.workerTid}, queued ${s.queuedFrames()} of ${s.ringFrames} frames\n" + flag +
                c.toString().removePrefix("UacCounters(").removeSuffix(")").split(", ").joinToString("\n")
        } catch (_: IllegalStateException) {
            return // freed meanwhile
        }
        ui.post { counters.text = text }
    }

    private fun log(line: String) {
        ui.post {
            logLines.addLast(line)
            while (logLines.size > 60) logLines.removeFirst()
            logView.text = logLines.joinToString("\n")
        }
    }
}
