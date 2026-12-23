package dev.kobachi.jetbrains.spannercg.ide

import java.awt.FlowLayout
import java.io.IOException
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.TitledSeparator
import com.intellij.util.ui.FormBuilder
import dev.kobachi.jetbrains.spannercg.core.Toolchain.Companion.resolve
import dev.kobachi.jetbrains.spannercg.core.ToolchainDetector

/** Provides the Settings > Tools > SpannerCG MCP configuration page. */
class BridgeConfigurable : Configurable {
	/** Node.js executable field. */
	private lateinit var node: TextFieldWithBrowseButton
	/** SpannerCG installation field. */
	private lateinit var spannercg: TextFieldWithBrowseButton
	/** Path validation result label. */
	private lateinit var checkResult: JLabel
	/** Automatic indexing checkbox. */
	private lateinit var autoIndex: JCheckBox
	/** Per-agent enablement controls. */
	private val targets = mutableMapOf<AgentTarget, JCheckBox>()

	/** Returns the display name of this configuration page. */
	override fun getDisplayName(): String {
		return "SpannerCG MCP"
	}

	/** Creates and initializes the configuration form. */
	override fun createComponent(): JComponent? {
		node = TextFieldWithBrowseButton().also {
			it.addBrowseFolderListener(null, FileChooserDescriptorFactory.singleFileOrDir())
		}
		spannercg = TextFieldWithBrowseButton().also {
			it.addBrowseFolderListener(null, FileChooserDescriptorFactory.singleFileOrDir())
		}
		val detect = JButton("Auto-detect")
		detect.addActionListener { detect(detect) }
		val check = JButton("Check Paths")
		check.addActionListener { check() }
		checkResult = JLabel()
		val checkRow = JPanel(FlowLayout(FlowLayout.LEADING, 4, 0))
		checkRow.add(detect)
		checkRow.add(check)
		checkRow.add(checkResult)
		autoIndex = JCheckBox("Create the index automatically when a project without one is opened")

		@Suppress("DialogTitleCapitalization")
		val form = FormBuilder.createFormBuilder()
			.addComponent(TitledSeparator("Installation"))
			.addLabeledComponent("Node.js path:", node)
			.addTooltip("The path printed by: which node (Windows: where node)")
			.addLabeledComponent("SpannerCG directory:", spannercg)
			.addTooltip("The directory passed to npm install --prefix, such as ~/tools/spannercg, or the package directory")
			.addComponent(checkRow)
			.addComponent(TitledSeparator("Indexing"))
			.addComponent(autoIndex)
			.addComponent(TitledSeparator("Enable for"))
		for (t in AgentTarget.entries) {
			if (!t.available()) {
				// Do not show targets unsupported by the current IDE.
				continue
			}
			val box = JCheckBox(t.label)
			targets[t] = box
			form.addComponent(box)
		}
		val panel = form
			.addTooltip("AI Chat needs the MCP Server plugin. Restart the IDE after changing this list.")
			.addComponentFillVertically(JPanel(), 0)
			.panel
		reset()
		return panel
	}

	/** Detects installed paths without overwriting edits made while detection is running. */
	private fun detect(button: JButton) {
		val nodeField = node
		val spannercgField = spannercg
		val nodeBefore = nodeField.text
		val spannercgBefore = spannercgField.text
		val target = checkResult
		button.isEnabled = false
		target.text = "Detecting..."
		ApplicationManager.getApplication().executeOnPooledThread {
			val result = try {
				ToolchainDetector().detect()
			} catch (_: InterruptedException) {
				Thread.currentThread().interrupt()
				ToolchainDetector.Result(null, null, listOf("Detection interrupted."))
			}
			ApplicationManager.getApplication().invokeLater({
				val errors = result.errors.toMutableList()
				if (result.node != null) {
					// Keep any manual edit made while the command was running.
					if (nodeField.text == nodeBefore) {
						// Fill the detected Node.js path when the field is unchanged.
						nodeField.text = result.node.toString()
					} else {
						errors.add("Node.js field changed during detection.")
					}
				}
				if (result.spannercg != null) {
					// Keep any manual edit made while the command was running.
					if (spannercgField.text == spannercgBefore) {
						// Fill the detected package path when the field is unchanged.
						spannercgField.text = result.spannercg.toString()
					} else {
						errors.add("SpannerCG field changed during detection.")
					}
				}
				target.text = if (errors.isEmpty()) {
					// Ask the user to verify detected versions separately.
					"Paths detected. Use Check Paths to verify them."
				} else {
					errors.joinToString(" ")
				}
				button.isEnabled = true
			}, ModalityState.any())
		}
	}

	/** Validates the configured executable paths asynchronously. */
	private fun check() {
		val n = node.text
		val s = spannercg.text
		val target = checkResult
		target.text = "Checking..."
		ApplicationManager.getApplication().executeOnPooledThread {
			val text = try {
				"Ready: " + resolve(n, s).versions()
			} catch (e: IOException) {
				e.message ?: "Unable to validate the configured paths."
			} catch (_: InterruptedException) {
				Thread.currentThread().interrupt()
				"Interrupted."
			}
			val shown = text
			ApplicationManager.getApplication().invokeLater({ target.text = shown }, ModalityState.any())
		}
	}

	/** Returns whether the current form differs from persisted settings. */
	override fun isModified(): Boolean {
		val d = BridgeSettings.instance.getState()
		return (node.text.trim() != d.nodePath) || (spannercg.text.trim() != d.spannercgPath) ||
				autoIndex.isSelected != d.autoIndex || targets.any { (target, box) ->
			box.isSelected != target.enabled(d)
		}
	}

	/** Validates and persists the current form values. */
	@Throws(ConfigurationException::class)
	override fun apply() {
		val n = node.text.trim()
		val s = spannercg.text.trim()
		try {
			if (targets.values.any { it.isSelected }) {
				// Validate paths only when at least one integration will use them.
				resolve(n, s)
			}
			val d = BridgeSettings.instance.getState()
			d.nodePath = n
			d.spannercgPath = s
			d.autoIndex = autoIndex.isSelected
			for (e in targets.entries) {
				val on = e.value.isSelected
				if (!on && e.key.enabled(d)) {
					// Remove an existing registration when the target is disabled.
					e.key.unregister()
				}
				e.key.setEnabled(d, on)
			}
			BridgeService.instance.settingsChanged()
		} catch (e: IOException) {
			throw ConfigurationException(e.message)
		}
	}

	/** Restores the persisted values into the form. */
	override fun reset() {
		val d = BridgeSettings.instance.getState()
		node.text = d.nodePath
		spannercg.text = d.spannercgPath
		autoIndex.isSelected = d.autoIndex
		targets.forEach { (target, box) -> box.isSelected = target.enabled(d) }
	}

	/** Releases references held by the configuration form. */
	override fun disposeUIResources() {
		targets.clear()
	}
}
