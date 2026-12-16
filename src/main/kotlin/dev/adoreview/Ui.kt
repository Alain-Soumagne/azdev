package dev.adoreview

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages

/** Runs [work] in the background, then [done] on the UI thread. Errors show as a notification. */
fun <T> background(
    project: Project,
    title: String,
    work: () -> T,
    failed: () -> Unit = {},
    done: (T) -> Unit,
) {
    val modality = ModalityState.defaultModalityState()
    ProgressManager.getInstance().run(object : Task.Backgroundable(project, title, true) {
        override fun run(indicator: ProgressIndicator) {
            try {
                val result = work()
                ApplicationManager.getApplication().invokeLater({ if (!project.isDisposed) done(result) }, modality)
            } catch (e: Exception) {
                notify(project, "$title: ${e.message ?: e.javaClass.simpleName}", NotificationType.ERROR)
                ApplicationManager.getApplication().invokeLater({ if (!project.isDisposed) failed() }, modality)
            }
        }
    })
}

fun notify(project: Project, message: String, type: NotificationType = NotificationType.INFORMATION) {
    NotificationGroupManager.getInstance().getNotificationGroup("Azure DevOps Server Review")
        .createNotification(message, type).notify(project)
}

fun askText(project: Project, title: String): String? =
    Messages.showMultilineInputDialog(project, "Comment (Markdown):", title, "", null, null)?.trim()?.takeIf { it.isNotEmpty() }
