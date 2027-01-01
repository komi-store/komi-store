package zed.rainxch.core.data.utils

import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.system.DesktopOs
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import javax.swing.filechooser.FileNameExtensionFilter

class DesktopShareManager : ShareManager {
    // The Flatpak sandbox only shares Downloads. Files saved anywhere else are lost when the app closes.
    override val canPickDirectory: Boolean = !DesktopOs.isFlatpak

    override fun shareText(text: String) {
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        val selection = StringSelection(text)
        clipboard.setContents(selection, null)
    }

    override fun shareFile(
        fileName: String,
        content: String,
        mimeType: String,
    ) {
        SwingUtilities.invokeLater {
            val chooser =
                JFileChooser().apply {
                    dialogTitle = "Save exported apps"
                    selectedFile = File(fileName)
                    fileFilter = FileNameExtensionFilter("JSON files", "json")
                }

            val result = chooser.showSaveDialog(null)
            if (result == JFileChooser.APPROVE_OPTION) {
                var file = chooser.selectedFile
                if (!file.name.endsWith(".json")) {
                    file = File(file.absolutePath + ".json")
                }
                file.writeText(content)
            }
        }
    }

    override fun pickFile(
        mimeType: String,
        onResult: (String?) -> Unit,
    ) {
        SwingUtilities.invokeLater {
            val chooser =
                JFileChooser().apply {
                    dialogTitle = "Select file to import"
                    fileFilter = FileNameExtensionFilter("JSON files", "json")
                }

            val result = chooser.showOpenDialog(null)
            if (result == JFileChooser.APPROVE_OPTION) {
                try {
                    val content = chooser.selectedFile.readText()
                    onResult(content)
                } catch (e: Exception) {
                    onResult(null)
                }
            } else {
                onResult(null)
            }
        }
    }

    override fun pickDirectory(
        title: String,
        onResult: (String?) -> Unit,
    ) {
        SwingUtilities.invokeLater {
            val chooser =
                JFileChooser().apply {
                    dialogTitle = title
                    fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                }

            val result = chooser.showOpenDialog(null)
            onResult(
                if (result == JFileChooser.APPROVE_OPTION) {
                    chooser.selectedFile.absolutePath
                } else {
                    null
                },
            )
        }
    }
}
