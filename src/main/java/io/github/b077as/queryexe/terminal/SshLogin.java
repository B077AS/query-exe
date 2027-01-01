package io.github.b077as.queryexe.terminal;

import io.github.b077as.queryexe.connection.SshConfig;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Watches what {@code ssh} prints for the question the connection's saved secret answers: the password of its user on its host, or
 * the passphrase of its key. It answers once, so a wrong secret is then typed by hand, and it stops looking after the start of the
 * session. Pure: it does not type anything itself.
 */
public class SshLogin {

    /** How much output may come before the question (a server's banner does). */
    private static final int LIMIT = 64 * 1024;

    /** Colours, cursor moves and window titles, which a terminal mixes into the text. */
    private static final Pattern ESCAPES =
            Pattern.compile("\u001B(?:\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)|\\[[0-?]*[ -/]*[@-~]|[@-Z\\\\-_])");

    private List<String> questions;
    private ByteArrayOutputStream seen = new ByteArrayOutputStream();
    private boolean done;

    private SshLogin(List<String> questions) {
        this.questions = questions;
    }

    /** Empty when no secret is saved, or nothing tells which question it would answer. */
    public static Optional<SshLogin> of(SshConfig ssh) {
        if (ssh.getSecret() == null || ssh.getSecret().isEmpty()) {
            return Optional.empty();
        }
        if (SshConfig.KEY.equals(ssh.getAuth())) {
            if (ssh.getKeyPath() == null || ssh.getKeyPath().isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new SshLogin(List.of(plain("Enter passphrase for key '" + ssh.getKeyPath() + "':"))));
        }
        String account = ssh.getUser() + "@" + ssh.getHost();
        return Optional.of(new SshLogin(List.of(plain(account + "'s password:"), plain("(" + account + ") Password:"))));
    }

    /** Whether the output so far ends in the question: true once, then never again. */
    public synchronized boolean asks(byte[] output) {
        if (done) {
            return false;
        }
        seen.writeBytes(output);
        String text = plain(ESCAPES.matcher(seen.toString(StandardCharsets.UTF_8)).replaceAll(""));
        boolean asked = questions.stream().anyMatch(text::endsWith);
        done = asked || seen.size() > LIMIT;
        return asked;
    }

    /** Without spaces and line breaks, which depend on how wide the terminal is, and with one kind of case and slash. */
    private static String plain(String text) {
        return text.replaceAll("\\s", "").replace('\\', '/').toLowerCase(Locale.ROOT);
    }
}
