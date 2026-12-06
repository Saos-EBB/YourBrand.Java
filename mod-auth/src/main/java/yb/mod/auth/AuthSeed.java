package yb.mod.auth;

import yb.ports.devseed.SeedAccounts;

import java.util.Optional;
import java.util.UUID;

/**
 * {@link SeedAccounts} für das Modul devseed. Wird nur im Mandanten dev registriert. Passwort mit denselben Längen
 * wie bei der Registrierung, normaler Argon2-Hash, aber ohne Mail, Rate-Limit und Leak-Prüfung.
 */
final class AuthSeed implements SeedAccounts {

    private final Accounts accounts;
    private final Passwords passwords;

    AuthSeed(Accounts accounts, Passwords passwords) {
        this.accounts = accounts;
        this.passwords = passwords;
    }

    @Override
    public UUID createVerified(String handle, String email, String password) {
        if (!Handles.valid(handle) || email == null || password == null) {
            throw new IllegalArgumentException("seed: Handle, E-Mail oder Passwort ungültig");
        }
        int len = password.codePointCount(0, password.length());
        if (len < AuthModule.MIN_PASSWORD || len > AuthModule.MAX_PASSWORD) {
            throw new IllegalArgumentException("seed: Passwortlänge ungültig");
        }
        Optional<UUID> existing = accounts.findByHandle(handle);
        return existing.orElseGet(() -> accounts.createVerified(handle, email, passwords.hash(password)));
    }

    @Override
    public Optional<UUID> findByHandle(String handle) {
        return accounts.findByHandle(handle);
    }
}
