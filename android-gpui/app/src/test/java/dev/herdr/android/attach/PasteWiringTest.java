package dev.herdr.android;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import org.junit.Test;

/**
 * How an image paste and the clear are wired into the composer and the terminal activity:
 * which owner the clear's undo uses, that a mixed or interrupted paste goes back to Android
 * whole, and that the upload checks the connection first. Pins on source text, kept until the
 * paste is decided by a class of its own (ComposerBar is being reworked separately).
 */
public final class PasteWiringTest {
    // Source-text pin: docs/source-pins.md, "attach".
    @Test public void clearUndoUsesTheDraftOwnerForSaveVisibilityAndRestore() throws Exception {
        String composer = SourceText.of("ComposerBar");
        assertTrue("the clear record must capture the same host + pane key as the draft",
                composer.contains("clearing.tap(drafts.owner(),"));
        assertTrue("B/t1 must not offer A/t1's Undo",
                composer.contains("clearing.open(drafts.owner(), wall())"));
        assertTrue("stale taps must also be checked before the draft is restored",
                composer.contains("clearing.undo(drafts.owner(), wall())"));
    }

    // Source-text pin: docs/source-pins.md, "attach".
    @Test public void adoptingALegacyDraftSavesItBeforeTheFirstEditOrLifecycleCallback() throws Exception {
        String composer = SourceText.of("ComposerBar");
        assertTrue("selecting the first host must persist the legacy draft adoption before showing it",
                composer.contains("drafts.setHost(onHost, revision, this::commitDrafts)"));
        assertTrue("migration clears the bare key and writes the host key in a synchronous transaction",
                composer.contains("preferences.edit().putString(DRAFTS, encoded).commit()"));
    }

    // Source-text pin: docs/source-pins.md, "attach".
    @Test public void nativePasteNewlinesDoNotSubmitTheDraft() throws Exception {
        String composer = SourceText.of("ComposerBar");
        int start = composer.indexOf("ContentInfo onReceiveContent(ContentInfo payload)");
        assertTrue("the native text field inserts a newline between clipboard items", start >= 0);
        String receive = composer.substring(start, composer.indexOf("edit.setSaveEnabled(false)", start));
        assertTrue("native paste must bypass the keyboard's newline-to-Enter logic",
                receive.indexOf("insertingNewline = true") >= 0
                        && receive.indexOf("insertingNewline = true") < receive.indexOf("super.onReceiveContent(payload)")
                        && receive.contains("finally"));
    }

    // Source-text pin: docs/source-pins.md, "attach".
    @Test public void theFieldKeepsTheWholeMixedPaste() throws Exception {
        String listener = SourceText.section(SourceText.of("ComposerBar"), "private void listenForImages(", "A session that a pane switch");
        assertTrue("a clip already known to be mixed goes straight to Android",
                listener.contains("if (!AttachImages.isImageClip(payload.getClip())) return payload;"));
    }

    // Source-text pin: docs/source-pins.md, "attach".
    @Test public void theExplicitPasteMenuDoesNotQueryProvidersOnTheUiThread() throws Exception {
        String menu = SourceText.section(SourceText.of("GpuiTerminalActivity"), "private void pasteImage()", "protected void onActivityResult(");
        assertFalse("the menu callback blocks on the clipboard provider's MIME query",
                menu.contains("getContentResolver().getType("));
        assertTrue("the menu must submit resolution to the paste worker", menu.contains("queueImagePaste("));
    }

    // Source-text pin: docs/source-pins.md, "attach".
    @Test public void aChangedPaneOrDraftCancelsThePasteBeforeItCanApply() throws Exception {
        String composer = SourceText.of("ComposerBar");
        assertTrue("a paste discarded after a pane or draft change must report the interruption",
                composer.contains("Image paste cancelled: you switched panes"));
        assertTrue("switching panes or editing the draft must invalidate a pending paste",
                composer.contains("paneStamp != pastePaneStamp") && composer.contains("draftStamp != pasteDraftStamp"));
    }

    // Source-text pin: docs/source-pins.md, "attach".
    @Test public void aPendingUploadChecksTheSavedConnectionRevisionBeforePutting() throws Exception {
        String activity = SourceText.of("GpuiTerminalActivity");
        String upload = SourceText.section(SourceText.of("GpuiTerminalActivity"), "private void attachOnWorker(", "private void attached(");
        assertTrue("a profile edit keeps its ID, so ID alone cannot authorize a queued put",
                upload.contains("requireAttachmentCurrent(target, pasteCurrent)")
                        && upload.lastIndexOf("requireAttachmentCurrent(target, pasteCurrent)")
                        < upload.indexOf("RemoteNative.putFile("));
        assertTrue("the revision must come from the saved connection that opened the session",
                activity.contains("RemoteHostStore.connectionRevision(target.host)")
                        && activity.contains("next.connectionRevision = host.connectionRevision"));
    }

    // Source-text pin: docs/source-pins.md, "attach".
    @Test public void everyClipboardItemIsClassifiedBeforeAnyPutAndMixedClipsGoBackWhole() throws Exception {
        String activity = SourceText.of("GpuiTerminalActivity");
        String worker = activity.substring(activity.indexOf("private boolean queueImagePaste("),
                activity.indexOf("@Override protected void onActivityResult("));
        assertTrue("classification must read the whole clip even if it exceeds the upload limit",
                worker.contains("i < clip.getItemCount();"));
        assertTrue("the mixed branch must post native insertion and bypass the image upload",
                worker.contains("main.post(") && worker.contains("nativePaste.run()")
                        && worker.indexOf("if (mixed || target == null)") < worker.indexOf("attachOnWorker(")
                        && SourceText.of("ComposerBar").contains("edit.onReceiveContent(payload)"));
    }

    // Source-text pin: docs/source-pins.md, "attach".
    @Test public void anEditHasItsOwnPasteInterruptionNotice() throws Exception {
        assertTrue(SourceText.of("ComposerBar").contains("Image paste cancelled: you edited the draft"));
    }
}
