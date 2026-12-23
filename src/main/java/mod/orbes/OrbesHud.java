package mod.orbes;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

public class OrbesHud implements ClientModInitializer {
    // "ORBES | ¡Has ganado + 229,82B Orbes en los últimos 60 segundos!"
    private static final Pattern MENSAJE = Pattern.compile(
            "^[^\\p{L}\\p{N}]*orbes\\b.*?ganado\\D*?(\\d[\\d.,]*)\\s*([a-z]{0,2})\\s*orbes",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.DOTALL);
    // Cada sufijo vale 1000 veces el anterior
    private static final List<String> SUFIJOS =
            List.of("", "k", "m", "b", "t", "q", "qi", "sx", "sp", "oc", "no", "dc");

    private final Path archivo = FabricLoader.getInstance().getConfigDir().resolve("orbeshud.properties");
    private double porMinuto, hoy, sesion;
    private String fecha = LocalDate.now().toString();
    private long inicio = System.currentTimeMillis(), ultimoVisto = 0;
    private String servidor;
    private boolean recibido = false, visible = true;
    private int x = 4, y = 40;

    @Override
    public void onInitializeClient() {
        cargar();

        ClientReceiveMessageEvents.GAME.register((mensaje, overlay) -> {
            if (!overlay) leer(mensaje.getString());
        });

        // La sesión solo se reinicia si cambias de servidor o estuviste fuera más de 30 s,
        // así no se borra al pasar del lobby a Gens.
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            String actual = client.getCurrentServer() == null ? "local" : client.getCurrentServer().ip;
            if (!Objects.equals(actual, servidor) || System.currentTimeMillis() - ultimoVisto > 30_000) {
                reiniciarSesion();
            }
            servidor = actual;
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.level != null) ultimoVisto = System.currentTimeMillis();
        });

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("orbeshud", "panel"),
                (g, delta) -> dibujar(g));

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
                literal("orbes")
                        .then(literal("ocultar").executes(c -> { visible = !visible; guardar(); return 1; }))
                        .then(literal("reiniciar").executes(c -> { reiniciarSesion(); return 1; }))
                        .then(literal("reiniciarhoy").executes(c -> { hoy = 0; guardar(); return 1; }))
                        .then(literal("mover")
                                .then(argument("x", IntegerArgumentType.integer(0))
                                        .then(argument("y", IntegerArgumentType.integer(0)).executes(c -> {
                                            x = IntegerArgumentType.getInteger(c, "x");
                                            y = IntegerArgumentType.getInteger(c, "y");
                                            guardar();
                                            c.getSource().sendFeedback(Component.literal("Panel movido."));
                                            return 1;
                                        }))))));
    }

    private void leer(String texto) {
        Matcher m = MENSAJE.matcher(texto.replaceAll("§.", ""));
        if (!m.find()) return;
        int nivel = SUFIJOS.indexOf(m.group(2).toLowerCase(Locale.ROOT));
        if (nivel < 0) return;
        double cantidad = numero(m.group(1), nivel > 0) * Math.pow(1000, nivel);
        cambiarDia();
        porMinuto = cantidad;
        hoy += cantidad;
        sesion += cantidad;
        recibido = true;
        guardar();
    }

    // Acepta 229.82 y 229,82, y también separadores de miles
    private static double numero(String s, boolean conSufijo) {
        s = s.replaceAll("[.,]+$", "");
        int ultimo = Math.max(s.lastIndexOf('.'), s.lastIndexOf(','));
        if (ultimo < 0) return Double.parseDouble(s);
        char sep = s.charAt(ultimo);
        boolean mezclados = s.indexOf(sep == '.' ? ',' : '.') >= 0;
        boolean repetido = s.indexOf(sep) != ultimo;
        boolean miles = !mezclados && (repetido || (!conSufijo && s.length() - ultimo - 1 == 3));
        if (miles) return Double.parseDouble(s.replaceAll("[.,]", ""));
        return Double.parseDouble(s.substring(0, ultimo).replaceAll("[.,]", "") + "." + s.substring(ultimo + 1));
    }

    private static String formato(double v) {
        int nivel = 0;
        while (v >= 999.995 && nivel < SUFIJOS.size() - 1) { v /= 1000; nivel++; }
        return String.format(Locale.US, "%.2f%s", v, SUFIJOS.get(nivel));
    }

    private void reiniciarSesion() {
        sesion = 0;
        porMinuto = 0;
        recibido = false;
        inicio = System.currentTimeMillis();
    }

    private void cambiarDia() {
        String ahora = LocalDate.now().toString();
        if (!ahora.equals(fecha)) { fecha = ahora; hoy = 0; }
    }

    private void dibujar(GuiGraphics g) {
        Minecraft mc = Minecraft.getInstance();
        if (!visible || mc.options.hideGui || mc.getDebugOverlay().showDebugScreen()) return;
        cambiarDia();
        Font font = mc.font;

        String[][] filas;
        if (!recibido) {
            filas = new String[][] {
                    {"Esperando el primer mensaje de ORBES...", "", ""},
                    {"Llega uno por minuto estando en Gens.", "", ""}};
        } else {
            long s = (System.currentTimeMillis() - inicio) / 1000;
            String tiempo = s >= 3600
                    ? String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                    : String.format("%d:%02d", s / 60, s % 60);
            filas = new String[][] {
                    {"Por minuto: ", formato(porMinuto), ""},
                    {"Por hora: ", formato(porMinuto * 60), ""},
                    {"Por día: ", formato(porMinuto * 1440), ""},
                    {"Hoy: ", formato(hoy), ""},
                    {"Sesión: ", formato(sesion), " en " + tiempo}};
        }

        int ancho = font.width("Orbes");
        for (String[] f : filas) ancho = Math.max(ancho, font.width(f[0] + f[1] + f[2]));
        int alto = 14 + filas.length * 10 + 2;

        g.fill(x, y, x + ancho + 10, y + alto, 0x80302040);
        g.fill(x, y, x + ancho + 10, y + 12, 0x80804090);
        g.fill(x, y, x + 2, y + alto, 0xFFD080FF);
        g.drawString(font, "Orbes", x + 6, y + 2, 0xFFFF55FF, true);

        int fy = y + 14;
        for (String[] f : filas) {
            int fx = x + 6;
            g.drawString(font, f[0], fx, fy, recibido ? 0xFFE0E0E0 : 0xFFAAAAAA, true);
            fx += font.width(f[0]);
            g.drawString(font, f[1], fx, fy, 0xFFFF55FF, true);
            g.drawString(font, f[2], fx + font.width(f[1]), fy, 0xFF888888, true);
            fy += 10;
        }
    }

    private void cargar() {
        if (!Files.exists(archivo)) return;
        try (Reader r = Files.newBufferedReader(archivo)) {
            Properties p = new Properties();
            p.load(r);
            x = Integer.parseInt(p.getProperty("x", "4"));
            y = Integer.parseInt(p.getProperty("y", "40"));
            visible = Boolean.parseBoolean(p.getProperty("visible", "true"));
            if (fecha.equals(p.getProperty("fecha"))) hoy = Double.parseDouble(p.getProperty("hoy", "0"));
        } catch (IOException | NumberFormatException e) {
            System.err.println("[OrbesHud] No se pudo leer la config: " + e.getMessage());
        }
    }

    private void guardar() {
        Properties p = new Properties();
        p.setProperty("x", String.valueOf(x));
        p.setProperty("y", String.valueOf(y));
        p.setProperty("visible", String.valueOf(visible));
        p.setProperty("fecha", fecha);
        p.setProperty("hoy", String.valueOf(hoy));
        try (Writer w = Files.newBufferedWriter(archivo)) {
            p.store(w, "Orbes HUD");
        } catch (IOException e) {
            System.err.println("[OrbesHud] No se pudo guardar: " + e.getMessage());
        }
    }
}
