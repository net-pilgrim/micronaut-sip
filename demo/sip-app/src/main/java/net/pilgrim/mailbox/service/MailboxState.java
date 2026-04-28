package net.pilgrim.mailbox.service;

import net.pilgrim.vxml.ast.VxmlDocument;
import net.pilgrim.vxml.loader.VxmlAudioLoader;
import net.pilgrim.vxml.loader.VxmlDocumentLoader;
import net.pilgrim.vxml.runtime.VxmlSession;
import net.pilgrim.vxml.speech.TtsClient;

sealed interface MailboxState permits MailboxState.Ready, MailboxState.Running, MailboxState.Completed, MailboxState.Terminated {

    MailboxSession.State toEnum();

    default void start(MailboxSession session,
                       VxmlDocument mailboxDoc,
                       VxmlDocumentLoader documentLoader,
                       VxmlAudioLoader audioLoader,
                       TtsClient ttsClient,
                       String mode) {}

    default void onVxmlDialogComplete(MailboxSession session) {}

    default void terminate(MailboxSession session) {}

    final class Ready implements MailboxState {
        @Override
        public MailboxSession.State toEnum() {
            return MailboxSession.State.READY;
        }

        @Override
        public void start(MailboxSession session,
                           VxmlDocument mailboxDoc,
                           VxmlDocumentLoader documentLoader,
                           VxmlAudioLoader audioLoader,
                           TtsClient ttsClient,
                           String mode) {
            session.setMailboxState(new Running());
            session.startInternal(mailboxDoc, documentLoader, audioLoader, ttsClient, mode);
        }

        @Override
        public void terminate(MailboxSession session) {
            session.setMailboxState(new Terminated());
            session.terminateInternal();
        }
    }

    final class Running implements MailboxState {
        @Override
        public MailboxSession.State toEnum() {
            return MailboxSession.State.VXML_RUNNING;
        }

        @Override
        public void onVxmlDialogComplete(MailboxSession session) {
            session.setMailboxState(new Completed());
            session.onVxmlDialogCompleteInternal();
        }

        @Override
        public void terminate(MailboxSession session) {
            session.setMailboxState(new Terminated());
            session.terminateInternal();
        }
    }

    final class Completed implements MailboxState {
        @Override
        public MailboxSession.State toEnum() {
            return MailboxSession.State.COMPLETED;
        }

        @Override
        public void terminate(MailboxSession session) {
            session.setMailboxState(new Terminated());
            session.terminateInternal();
        }
    }

    final class Terminated implements MailboxState {
        @Override
        public MailboxSession.State toEnum() {
            return MailboxSession.State.TERMINATED;
        }
    }
}
