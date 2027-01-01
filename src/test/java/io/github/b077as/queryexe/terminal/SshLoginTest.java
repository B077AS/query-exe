package io.github.b077as.queryexe.terminal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import io.github.b077as.queryexe.connection.SshConfig;

class SshLoginTest {

    private static SshLogin login(String auth, String keyPath) {
        return SshLogin.of(SshConfig.builder().host("db.example.com").user("deploy").auth(auth).keyPath(keyPath).secret("s3cret").build())
                .orElseThrow();
    }

    private static boolean asks(SshLogin login, String output) {
        return login.asks(output.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void thePasswordQuestionIsAnsweredOnceEvenWhenItArrivesInPieces() {
        SshLogin login = login(SshConfig.PASSWORD, null);
        assertFalse(asks(login, "\u001B[?25l\u001B[2Jdeploy@db.exam"));
        assertTrue(asks(login, "ple.com's password: \u001B]0;ssh\u0007\u001B[?25h"));
        assertFalse(asks(login, "\r\ndeploy@db.example.com's password: "));
    }

    @Test
    void anotherAccountAndAQuotedQuestionAreNotAnswered() {
        SshLogin login = login(SshConfig.PASSWORD, null);
        assertFalse(asks(login, "root@db.example.com's password: "));
        assertFalse(asks(login, "\r\ndeploy@db.example.com's password: is what you will be asked\r\n$ "));
        assertTrue(asks(login, "\r\n(deploy@db.example.com) Password: "));
    }

    @Test
    void thePassphraseOfTheConnectionsOwnKeyOnly() {
        SshLogin login = login(SshConfig.KEY, "C:\\keys\\id_ed25519");
        assertFalse(asks(login, "Enter passphrase for key 'C:\\Users\\me/.ssh/id_rsa': "));
        assertTrue(asks(login, "\r\nEnter passphrase for key 'C:\\keys\\id_ed25519': "));
    }

    @Test
    void nothingToAnswerWithoutASavedSecret() {
        assertTrue(SshLogin.of(SshConfig.builder().host("h").user("u").auth(SshConfig.PASSWORD).build()).isEmpty());
    }
}
