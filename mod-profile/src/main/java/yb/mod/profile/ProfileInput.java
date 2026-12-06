package yb.mod.profile;

/** Die Textfelder eines Profils, wie sie der User sendet (Eingabe, wird in {@link Profiles#save} geprüft). */
public record ProfileInput(String displayName, String city, String bio, String aboutMe, String music, String movies,
                           String quote, boolean published) {
}
