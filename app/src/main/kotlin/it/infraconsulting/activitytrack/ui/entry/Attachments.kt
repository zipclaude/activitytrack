/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.ui.entry

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import it.infraconsulting.activitytrack.R
import it.infraconsulting.activitytrack.data.db.AttachmentEntity
import it.infraconsulting.activitytrack.data.db.AttachmentKind
import it.infraconsulting.activitytrack.data.repo.AttachmentRepository
import it.infraconsulting.activitytrack.data.repo.ValidationException
import it.infraconsulting.activitytrack.data.repo.ValidationException.Reason
import it.infraconsulting.activitytrack.data.settings.SettingsRepository
import it.infraconsulting.activitytrack.ui.ActionViewModel
import it.infraconsulting.activitytrack.ui.appViewModel
import it.infraconsulting.activitytrack.ui.common.ColoredActionButton
import it.infraconsulting.activitytrack.ui.common.DialogAction
import it.infraconsulting.activitytrack.ui.common.DialogButtonKind
import it.infraconsulting.activitytrack.ui.common.DialogButtons
import it.infraconsulting.activitytrack.ui.common.INDIGO
import it.infraconsulting.activitytrack.ui.common.Importance
import it.infraconsulting.activitytrack.ui.common.PURPLE
import it.infraconsulting.activitytrack.ui.common.RowIcon
import it.infraconsulting.activitytrack.ui.common.SectionHeader
import it.infraconsulting.activitytrack.ui.common.SmallListRow
import it.infraconsulting.activitytrack.ui.common.TEAL
import it.infraconsulting.activitytrack.ui.common.TextInput
import it.infraconsulting.activitytrack.ui.common.clockOf
import it.infraconsulting.activitytrack.ui.common.reasonText
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/* Attachments of one entry (M3): photo, voice note, file; stored in the user data folder. */
class AttachmentsViewModel(
	private val entryId: Long,
	private val repo: AttachmentRepository,
	private val settings: SettingsRepository,
) : ActionViewModel() {
	val items = repo.observe(entryId).state(emptyList())

	private suspend fun tree(): Uri = settings.current().rootUri?.toUri() ?: throw StorageFailure()

	/* Copies [source] into the folder, to the end even when the screen is left meanwhile. */
	fun add(kind: AttachmentKind, source: Uri, mime: String, ext: String) = run {
		withContext(NonCancellable) { storage { repo.add(tree(), entryId, kind, source, mime, ext) } }
	}

	/* A photo or voice note in the app's cache, the only copy there is until it is in the folder. */
	class Capture(val kind: AttachmentKind, val file: File, val mime: String, val ext: String)

	/* the captures the folder did not take (moved, full, revoked): kept, to try again or discard */
	private val _unsaved = MutableStateFlow<List<Capture>>(emptyList())
	val unsaved = _unsaved.asStateFlow()

	/* Copies a capture into the folder; its file goes only once it is there. */
	fun add(c: Capture) = run {
		withContext(NonCancellable) {
			try {
				storage { repo.add(tree(), entryId, c.kind, Uri.fromFile(c.file), c.mime, c.ext) }
				c.file.delete()
			} catch (e: ValidationException) {
				_unsaved.value += c
				throw e
			}
		}
	}

	fun retry(c: Capture) {
		_unsaved.value -= c
		add(c)
	}

	fun discard(c: Capture) {
		_unsaved.value -= c
		c.file.delete()
		clearError()
	}

	fun delete(a: AttachmentEntity) = run { storage { repo.delete(tree(), a) } }

	/* what the photo, voice note or file is (issue #185): trimmed, blank = none */
	fun setDescription(a: AttachmentEntity, text: String, done: () -> Unit = {}) = run(done) { repo.setDescription(a.id, text) }

	fun open(context: Context, a: AttachmentEntity) = run {
		/* synced from the server, file not here yet (issue #116): fetch it now */
		if (a.relPath.isEmpty()) {
			it.infraconsulting.activitytrack.sync.SyncWorker.now(context, files = true)
			throw ValidationException(Reason.FILE_COMING)
		}
		val uri = storage { repo.uriOf(tree(), a) } ?: throw ValidationException(Reason.NOT_FOUND)
		try {
			context.startActivity(
				Intent(Intent.ACTION_VIEW).setDataAndType(uri, a.mime)
					.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
			)
		} catch (e: ActivityNotFoundException) {
			throw ValidationException(Reason.NO_VIEWER)
		}
	}

	private class StorageFailure : Exception()

	/* I/O on the data folder (moved, full, revoked) is reported, not thrown at the UI. */
	private suspend fun <T> storage(block: suspend () -> T): T =
		try {
			block()
		} catch (e: ValidationException) {
			throw e
		} catch (e: Exception) {
			throw ValidationException(Reason.STORAGE, e.message)
		}
}

@Composable
fun AttachmentsSection(entryId: Long, zone: ZoneId) {
	val vm = attachmentsViewModel(entryId)
	val items by vm.items.collectAsState()
	val error by vm.error.collectAsState()
	val context = LocalContext.current
	var selected by remember { mutableStateOf<AttachmentEntity?>(null) }
	var deleting by remember { mutableStateOf<AttachmentEntity?>(null) }

	if (items.isNotEmpty() || error != null)
		Column(modifier = Modifier.padding(bottom = 8.dp)) {
			SectionHeader(stringResource(R.string.attachments))
			for (a in items)
				/* small rows: a tap opens the dialog, a swipe asks to delete (issue #183) */
				SmallListRow(
					title = kindLabel(a.kind),
					subtitle = attachmentSubtitle(a.description, clockOf(a.createdUtcMs, zone) + " · " + dateOf(a.createdUtcMs, zone)),
					leading = { val (icon, color) = attachmentIcon(a.kind); RowIcon(icon, color) },
					onClick = { vm.clearError(); selected = a },
					onDelete = { vm.clearError(); deleting = a },
				)
			error?.let { Text(reasonText(it), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp)) }
		}

	selected?.let { a -> AttachmentDialog(a, vm, context) { selected = null } }
	deleting?.let { a ->
		ConfirmDialog(stringResource(R.string.confirm_delete, kindLabel(a.kind)), { deleting = null }) {
			deleting = null
			vm.delete(a)
		}
	}
}

/* the icon and colour of the add button that makes this kind of attachment */
private fun attachmentIcon(kind: AttachmentKind): Pair<Int, androidx.compose.ui.graphics.Color> = when (kind) {
	AttachmentKind.PHOTO -> R.drawable.ic_camera to PURPLE
	AttachmentKind.AUDIO -> R.drawable.ic_mic to TEAL
	AttachmentKind.FILE -> R.drawable.ic_attach to INDIGO
	AttachmentKind.RECEIPT -> R.drawable.ic_euro to it.infraconsulting.activitytrack.ui.common.MAGENTA
}

/* The description, when set, over the time the attachment was made (issue #185). */
internal fun attachmentSubtitle(description: String?, time: String): String =
	description?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it\n$time" } ?: time

/*
 * A tap on an attachment (issues #185, #186): its description, typed and
 * saved here, and buttons to delete it (asked first: the file goes), open
 * it (keeping a description typed), close or save.
 */
@Composable
private fun AttachmentDialog(a: AttachmentEntity, vm: AttachmentsViewModel, context: Context, onClose: () -> Unit) {
	var text by remember(a.id) { mutableStateOf(a.description.orEmpty()) }
	var deleting by remember(a.id) { mutableStateOf(false) }
	val changed = text.trim() != a.description.orEmpty()
	AlertDialog(
		onDismissRequest = onClose,
		title = { Text(kindLabel(a.kind)) },
		text = {
			Column(Modifier.padding(top = 8.dp)) {
				TextInput(stringResource(R.string.field_description), text, { text = it }, singleLine = false, importance = Importance.OPTIONAL)
			}
		},
		confirmButton = {
			DialogButtons(
				listOf(
					DialogAction(stringResource(R.string.action_delete), DialogButtonKind.DANGER_OUTLINED) { deleting = true },
					DialogAction(stringResource(R.string.action_open)) {
						if (changed) vm.setDescription(a, text)
						vm.open(context, a)
						onClose()
					},
					DialogAction(stringResource(R.string.action_cancel), onClick = onClose),
					DialogAction(stringResource(R.string.action_save), DialogButtonKind.PRIMARY) {
						if (changed) vm.setDescription(a, text, onClose) else onClose()
					},
				),
			)
		},
	)
	if (deleting)
		ConfirmDialog(stringResource(R.string.confirm_delete, kindLabel(a.kind)), { deleting = false }) {
			deleting = false
			vm.delete(a)
			onClose()
		}
}

@Composable
private fun attachmentsViewModel(entryId: Long) =
	appViewModel(key = "attachments/$entryId") { AttachmentsViewModel(entryId, it.attachments, it.settings) }

/*
 * Photo, voice note, file asked from the add row at the top of the entry
 * screen (issue #37). Composed outside the lazy list, which leaves out the
 * sections scrolled away.
 */
@Composable
fun AttachmentAdder(entryId: Long, request: AddRequest?, onHandled: () -> Unit) {
	val vm = attachmentsViewModel(entryId)
	val context = LocalContext.current
	var recording by remember { mutableStateOf(false) }

	/* camera writes into the app cache through FileProvider, then the file is copied */
	var pendingPhoto by rememberSaveable { mutableStateOf<String?>(null) }
	val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
		val f = pendingPhoto?.let(::File) ?: return@rememberLauncherForActivityResult
		pendingPhoto = null
		if (ok)
			vm.add(AttachmentsViewModel.Capture(AttachmentKind.PHOTO, f, "image/jpeg", "jpg"))
		else
			f.delete()
	}
	val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
		uri ?: return@rememberLauncherForActivityResult
		val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
		val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin"
		vm.add(AttachmentKind.FILE, uri, mime, ext)
	}
	val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
		if (granted)
			recording = true
	}

	/* photo, voice note, file from the add row at the top of the screen (issue #37) */
	androidx.compose.runtime.LaunchedEffect(request) {
		when (request) {
			AddRequest.PHOTO -> {
				vm.clearError()
				val f = captureFile(context, "jpg")
				pendingPhoto = f.path
				takePicture.launch(FileProvider.getUriForFile(context, "${context.packageName}.files", f))
			}
			AddRequest.VOICE -> {
				vm.clearError()
				if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
					recording = true
				else
					askMic.launch(Manifest.permission.RECORD_AUDIO)
			}
			AddRequest.FILE -> {
				vm.clearError()
				pickFile.launch(arrayOf("*/*"))
			}
			else -> return@LaunchedEffect
		}
		onHandled()
	}
	if (recording)
		VoiceRecorderDialog(
			onDone = { f -> recording = false; vm.add(AttachmentsViewModel.Capture(AttachmentKind.AUDIO, f, "audio/mp4", "m4a")) },
			onCancel = { recording = false },
		)

	val unsaved by vm.unsaved.collectAsState()
	val error by vm.error.collectAsState()
	unsaved.firstOrNull()?.let { c ->
		AlertDialog(
			/* the only copy: it goes on a button, not on a tap beside the dialog */
			onDismissRequest = {},
			title = { Text(kindLabel(c.kind)) },
			text = {
				Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
					Text(stringResource(R.string.att_not_saved))
					error?.let { Text(reasonText(it), color = MaterialTheme.colorScheme.error) }
				}
			},
			confirmButton = {
				DialogButtons(
					listOf(
						DialogAction(stringResource(R.string.short_discard), DialogButtonKind.DANGER_OUTLINED) { vm.discard(c) },
						DialogAction(stringResource(R.string.dictation_retry), DialogButtonKind.PRIMARY) { vm.retry(c) },
					),
				)
			},
		)
	}
}

/*
 * Voice note: AAC in MPEG-4 (.m4a) into the cache, no length limit, explicit
 * stop (owner decision 2026-10-17). Annulla and back discard the take; the
 * screen drawn anew (rotated, dark theme) ends it and keeps what was recorded.
 */
@Composable
private fun VoiceRecorderDialog(onDone: (File) -> Unit, onCancel: () -> Unit) {
	val context = LocalContext.current
	val file = remember { captureFile(context, "m4a") }
	var startedMs by remember { mutableLongStateOf(0L) }
	var elapsed by remember { mutableLongStateOf(0L) }
	var saved by remember { mutableStateOf(false) }
	val recorder = remember {
		runCatching {
			MediaRecorder(context).apply {
				setAudioSource(MediaRecorder.AudioSource.MIC)
				setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
				setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
				setAudioEncodingBitRate(64_000)
				setAudioSamplingRate(44_100)
				setOutputFile(file.path)
				prepare()
				start()
			}
		}.getOrNull()
	}
	val activity = LocalActivity.current
	DisposableEffect(Unit) {
		startedMs = System.currentTimeMillis()
		onDispose {
			val stopped = saved || runCatching { recorder?.stop() }.isSuccess
			recorder?.release()
			if (!saved && stopped && recorder != null && activity?.isChangingConfigurations == true)
				onDone(file)
			else if (!saved)
				file.delete()
		}
	}
	LaunchedEffect(Unit) {
		while (true) {
			elapsed = System.currentTimeMillis() - startedMs
			delay(500)
		}
	}
	AlertDialog(
		onDismissRequest = onCancel,
		/* a tap beside the dialog would throw the take away */
		properties = DialogProperties(dismissOnClickOutside = false),
		title = { Text(stringResource(R.string.att_add_voice)) },
		text = {
			Text(
				if (recorder == null) stringResource(R.string.att_record_failed)
				else stringResource(R.string.att_recording, "%d:%02d".format(elapsed / 60_000, elapsed / 1000 % 60)),
			)
		},
		confirmButton = {
			DialogButtons(
				listOfNotNull(
					DialogAction(stringResource(R.string.action_cancel), onClick = onCancel),
					recorder?.let { r ->
						DialogAction(stringResource(R.string.att_stop_save), DialogButtonKind.PRIMARY) {
							/* stopped at once there is nothing recorded: stop() throws and the file is not a sound */
							if (runCatching { r.stop() }.isSuccess) {
								saved = true
								onDone(file)
							} else
								onCancel()
						}
					},
				),
			)
		},
	)
}

private fun captureFile(context: Context, ext: String): File =
	File(context.cacheDir, "captures").apply { mkdirs() }.let { File(it, "${UUID.randomUUID()}.$ext") }

private fun dateOf(ms: Long, zone: ZoneId) = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().toString()

@Composable
private fun kindLabel(kind: AttachmentKind) = stringResource(
	when (kind) {
		AttachmentKind.PHOTO -> R.string.att_photo
		AttachmentKind.AUDIO -> R.string.att_audio
		AttachmentKind.RECEIPT -> R.string.att_receipt
		AttachmentKind.FILE -> R.string.att_file
	},
)
