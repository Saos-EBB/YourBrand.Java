package yb.mod.devseed;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/** Deterministische Testdaten (feste Namensliste, Zufall aus {@code Random(42 + Index)}) und das Foto aus Java2D. */
final class SeedData {

    static final List<String> NAMES = List.of("Anna", "Ben", "Clara", "David", "Elif", "Felix", "Greta", "Hannes",
            "Ida", "Jonas", "Klara", "Lukas", "Mara", "Noah", "Olivia", "Paul", "Rosa", "Samir", "Tina", "Uwe",
            "Vera", "Willi", "Xenia", "Yusuf", "Zoe", "Lena", "Max", "Nora", "Tim", "Mia");

    /** Dieselben 40 Slugs wie {@code profile/001.sql} (devseed darf die Tabelle nicht lesen). */
    static final List<String> INTERESTS = List.of("music", "movies", "series", "books", "travel", "hiking", "cycling",
            "running", "swimming", "fitness", "yoga", "football", "tennis", "climbing", "skiing", "dancing", "cooking",
            "baking", "wine", "coffee", "photography", "painting", "theatre", "concerts", "festivals", "gaming",
            "boardgames", "technology", "programming", "gardening", "animals", "dogs", "cats", "fashion", "nature",
            "camping", "volunteering", "languages", "meditation", "cars");

    private static final Color[] COLORS = {new Color(0xC0392B), new Color(0x2980B9), new Color(0x27AE60),
            new Color(0x8E44AD), new Color(0xD35400), new Color(0x16A085), new Color(0x2C3E50), new Color(0xB7950B)};

    record Person(String name, LocalDate birthDate, double lat, double lon, List<String> interests, byte[] photo) {
    }

    static {
        System.setProperty("java.awt.headless", "true");
    }

    private SeedData() {
    }

    /** Die Person mit Index {@code index} (ab 1): gleiche Config und gleicher Tag ergeben dieselbe Person. */
    static Person person(int index, DevseedConfig cfg, LocalDate today) {
        Random rnd = new Random(42L + index);
        String name = NAMES.get(rnd.nextInt(NAMES.size()));
        int age = 20 + rnd.nextInt(26);
        // Der Geburtstag liegt höchstens 300 Tage nach dem Stichtag des Alters: das Alter ist also 20 bis 45.
        LocalDate birth = today.minusYears(age).minusDays(rnd.nextInt(300));
        // Gleichverteilt im Kreis: Radius mit Wurzel, 111,32 km je Breitengrad.
        double r = cfg.radiusKm() * Math.sqrt(rnd.nextDouble());
        double theta = rnd.nextDouble() * 2 * Math.PI;
        double lat = cfg.lat() + r * Math.cos(theta) / 111.32;
        double lon = cfg.lon() + r * Math.sin(theta) / (111.32 * Math.cos(Math.toRadians(cfg.lat())));
        List<String> all = new ArrayList<>(INTERESTS);
        Collections.shuffle(all, rnd);
        List<String> interests = List.copyOf(all.subList(0, 3 + rnd.nextInt(4)));
        Color color = COLORS[rnd.nextInt(COLORS.length)];
        return new Person(name, birth, lat, lon, interests, photo(name, color));
    }

    /** PNG 400x400: Farbfläche mit den Initialen (Java2D im Headless-Modus). */
    static byte[] photo(String name, Color color) {
        BufferedImage img = new BufferedImage(400, 400, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(color);
            g.fillRect(0, 0, 400, 400);
            g.setColor(Color.WHITE);
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 180));
            String initials = name.substring(0, 1).toUpperCase();
            FontMetrics fm = g.getFontMetrics();
            g.drawString(initials, (400 - fm.stringWidth(initials)) / 2, (400 - fm.getHeight()) / 2 + fm.getAscent());
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(img, "png", out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }
}
