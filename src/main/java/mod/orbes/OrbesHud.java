package mod.orbes;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import org.lwjgl.glfw.GLFW;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

public class OrbesHud implements ClientModInitializer {
    private static final String NUM = "(\\d[\\d.,]*)\\s*(qa|qi|sx|sp|oc|no|dc|[kmbtq])?";
    // Solo líneas del servidor que empiezan por "ORBES |", "ORBES »" u "ORBES:"
    private static final Pattern PREFIJO = Pattern.compile(
            "^[^\\p{L}\\p{N}]*orbes\\s*[|»:]", Pattern.CASE_INSENSITIVE);
    private static final Pattern GANADOS = Pattern.compile(
            NUM + "\\s*[◆✦★]?\\s*orbes", Pattern.CASE_INSENSITIVE);
    private static final Pattern BONUS = Pattern.compile(
            "\\(\\s*\\+?\\s*" + NUM + "\\s*(?:de\\s+)?bonus", Pattern.CASE_INSENSITIVE);
    private static final Pattern SEGUNDOS = Pattern.compile("(\\d+)\\s*segundos", Pattern.CASE_INSENSITIVE);
    // Cada sufijo vale 1000 veces el anterior
    private static final List<String> SUFIJOS =
            List.of("", "k", "m", "b", "t", "q", "qi", "sx", "sp", "oc", "no", "dc");

    private final Path archivo = FabricLoader.getInstance().getConfigDir().resolve("orbeshud.properties");
    private double hoy, sesion;
    private final Deque<Double> recientes = new ArrayDeque<>(); // por minuto, últimos 5 mensajes
    private String fecha = claveDia(), ultimaLinea = "";
    private long tiempoMs, ultimoTickMs, ultimoMensajeMs;
    private boolean visible = true;
    private int x = 4, y = 40;
    private static final String[] TEMAS = {"Morado", "Cian", "Verde", "Dorado", "Rojo"};
    private static final int[] COLORES = {0xC77DFF, 0x4CC9F0, 0x70E000, 0xFFC300, 0xFF5D73};
    private static final String[] NOMBRES = {"Por minuto", "Por hora", "Por día", "Hoy", "Sesión"};
    private final boolean[] ver = {true, true, true, true, true};
    private int tema = 0, opacidad = 70;
    private float escala = 1.0f;
    private boolean borde = true, abrirEditor = false;

    @Override
    public void onInitializeClient() {
        cargar();

        ClientReceiveMessageEvents.GAME.register((mensaje, overlay) -> {
            if (!overlay) leer(mensaje.getString());
        });

        // El tiempo de sesión solo avanza mientras estás en Gens
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);

        KeyMapping tecla = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "Orbes HUD: editar panel", GLFW.GLFW_KEY_O, KeyMapping.Category.MISC));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (tecla.consumeClick()) abrirEditor = true;
            if (abrirEditor) { abrirEditor = false; mc.setScreen(new Editor()); }
        });

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("orbeshud", "panel"),
                (g, delta) -> {
                    Minecraft mc = Minecraft.getInstance();
                    if (visible && !mc.options.hideGui && !mc.getDebugOverlay().showDebugScreen()
                            && !(mc.screen instanceof Editor)) dibujar(g);
                });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
                literal("orbes")
                        .then(literal("editar").executes(c -> { abrirEditor = true; return 1; }))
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
        String linea = texto.replaceAll("§.", "").trim();
        if (!PREFIJO.matcher(linea).find()) return;
        double cantidad = extraer(GANADOS, linea);
        if (cantidad <= 0) return;
        cantidad += extraer(BONUS, linea);

        long ahora = System.currentTimeMillis();
        // El mismo mensaje repetido en menos de 45 s no se cuenta dos veces
        if (linea.equals(ultimaLinea) && ahora - ultimoMensajeMs < 45_000) return;
        ultimaLinea = linea;

        Matcher m = SEGUNDOS.matcher(linea);
        int seg = m.find() ? Integer.parseInt(m.group(1)) : 60;
        if (seg <= 0 || seg > 3600) seg = 60;

        if (recientes.isEmpty()) tiempoMs = Math.max(tiempoMs, seg * 1000L);
        recientes.addLast(cantidad * 60.0 / seg);
        while (recientes.size() > 5) recientes.removeFirst();

        cambiarDia();
        hoy += cantidad;
        sesion += cantidad;
        ultimoMensajeMs = ahora;
        guardar();
    }

    private static double extraer(Pattern patron, String linea) {
        Matcher m = patron.matcher(linea);
        if (!m.find()) return 0;
        String sufijo = m.group(2) == null ? "" : m.group(2).toLowerCase(Locale.ROOT);
        if (sufijo.equals("qa")) sufijo = "q";
        int nivel = SUFIJOS.indexOf(sufijo);
        return numero(m.group(1), nivel > 0) * Math.pow(1000, nivel);
    }

    private double porMinuto() {
        return recientes.stream().mapToDouble(Double::doubleValue).average().orElse(0);
    }

    private void tick(Minecraft mc) {
        boolean enGens = false;
        if (mc.level != null) {
            Objective o = mc.level.getScoreboard().getDisplayObjective(DisplaySlot.SIDEBAR);
            enGens = o != null && o.getDisplayName().getString().toUpperCase(Locale.ROOT).contains("GENS");
        }
        long ahora = System.currentTimeMillis();
        if (enGens && !recientes.isEmpty() && ultimoTickMs > 0) {
            tiempoMs += Math.max(0, Math.min(ahora - ultimoTickMs, 1000));
        }
        ultimoTickMs = enGens ? ahora : 0;
    }

    // El día cambia a las 21:00 de Madrid
    private static String claveDia() {
        return ZonedDateTime.now(ZoneId.of("Europe/Madrid")).minusHours(21).toLocalDate().toString();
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
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
                + SUFIJOS.get(nivel);
    }

    private void reiniciarSesion() {
        recientes.clear();
        sesion = 0;
        tiempoMs = 0;
        ultimoMensajeMs = 0;
    }

    private void cambiarDia() {
        String ahora = claveDia();
        if (!ahora.equals(fecha)) { fecha = ahora; hoy = 0; }
    }

    private static String duracion(long ms) {
        long s = Math.max(0, ms / 1000);
        return s >= 3600
                ? String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                : String.format("%d:%02d", s / 60, s % 60);
    }

    // Devuelve {ancho, alto} sin escalar
    private int[] medidas(List<String[]> filas, Font font) {
        int ancho = 110;
        for (String[] f : filas) {
            ancho = Math.max(ancho, font.width(f[0]) + font.width(f[1]) + 24);
        }
        return new int[] {ancho, 22 + filas.size() * 11 + 3};
    }

    // Cada fila es {etiqueta, valor}; sin valor es una línea de aviso
    private List<String[]> filas() {
        List<String[]> filas = new ArrayList<>();
        if (recientes.isEmpty()) {
            filas.add(new String[] {"Esperando el primer mensaje...", ""});
            filas.add(new String[] {"Llega uno por minuto en Gens.", ""});
            return filas;
        }
        double pm = porMinuto();
        String[] valores = {formato(pm), formato(pm * 60), formato(pm * 1440), formato(hoy), formato(sesion)};
        for (int i = 0; i < 5; i++) {
            if (ver[i]) filas.add(new String[] {NOMBRES[i], valores[i]});
        }
        if (ver[4]) filas.add(new String[] {"Tiempo", duracion(tiempoMs)});
        long sinDatos = System.currentTimeMillis() - ultimoMensajeMs;
        if (sinDatos >= 90_000) filas.add(new String[] {"Sin datos hace " + duracion(sinDatos), ""});
        return filas;
    }

    private void dibujar(GuiGraphics g) {
        cambiarDia();
        Font font = Minecraft.getInstance().font;
        List<String[]> filas = filas();
        int[] m = medidas(filas, font);
        int ancho = m[0], alto = m[1];
        int color = 0xFF000000 | COLORES[tema];
        int fondo = (opacidad * 255 / 100) << 24 | 0x12101A;

        // Que nunca quede fuera de la pantalla
        int px = Math.max(0, Math.min(x, g.guiWidth() - (int) (ancho * escala)));
        int py = Math.max(0, Math.min(y, g.guiHeight() - (int) (alto * escala)));

        g.pose().pushMatrix();
        g.pose().translate(px, py);
        g.pose().scale(escala, escala);

        // Fondo con esquinas recortadas
        g.fill(1, 0, ancho - 1, 1, fondo);
        g.fill(0, 1, ancho, alto - 1, fondo);
        g.fill(1, alto - 1, ancho - 1, alto, fondo);
        g.fill(1, 1, ancho - 1, 17, 0x30000000 | COLORES[tema]);
        g.fill(6, 17, ancho - 6, 18, color);
        if (borde) {
            g.fill(1, 0, ancho - 1, 1, color);
            g.fill(1, alto - 1, ancho - 1, alto, color);
            g.fill(0, 1, 1, alto - 1, color);
            g.fill(ancho - 1, 1, ancho, alto - 1, color);
        }
        g.drawString(font, "✦ ORBES", 7, 5, color, true);

        int fy = 22;
        for (String[] f : filas) {
            g.drawString(font, f[0], 7, fy, 0xFFB8B5C4, true);
            if (!f[1].isEmpty()) g.drawString(font, f[1], ancho - 7 - font.width(f[1]), fy, color, true);
            fy += 11;
        }
        g.pose().popMatrix();
    }

    private class Editor extends Screen {
        private boolean arrastrando;
        private double difX, difY;

        Editor() {
            super(Component.literal("Editar Orbes HUD"));
        }

        @Override
        protected void init() {
            int bx = width - 126, by = 24;
            boton(bx, by, "Color: " + TEMAS[tema], () -> tema = (tema + 1) % TEMAS.length);
            boton(bx, by += 18, "Fondo: " + opacidad + "%", () -> opacidad = opacidad >= 100 ? 0 : opacidad + 10);
            boton(bx, by += 18, "Tamaño: " + Math.round(escala * 100) + "%",
                    () -> escala = escala >= 2.0f ? 0.5f : Math.round(escala * 10 + 1) / 10f);
            boton(bx, by += 18, "Borde: " + (borde ? "sí" : "no"), () -> borde = !borde);
            for (int i = 0; i < 5; i++) {
                int n = i;
                boton(bx, by += 18, NOMBRES[i] + ": " + (ver[i] ? "sí" : "no"), () -> ver[n] = !ver[n]);
            }
            boton(bx, by += 18, visible ? "Panel: visible" : "Panel: oculto", () -> visible = !visible);
            boton(bx, by += 18, "Restablecer posición", () -> { x = 4; y = 40; });
            boton(bx, by += 18, "Listo", this::onClose);
        }

        private void boton(int bx, int by, String texto, Runnable accion) {
            addRenderableWidget(Button.builder(Component.literal(texto), b -> {
                accion.run();
                guardar();
                if (minecraft.screen == this) rebuildWidgets();
            }).bounds(bx, by, 120, 16).build());
        }

        @Override
        public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float delta) {
            g.fill(0, 0, width, height, 0x60000000);
        }

        @Override
        public void render(GuiGraphics g, int mouseX, int mouseY, float delta) {
            dibujar(g);
            super.render(g, mouseX, mouseY, delta);
            g.drawString(font, "Arrastra el panel con el mouse. La rueda cambia el tamaño.",
                    6, height - 12, 0xFFFFFFFF, true);
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent e, boolean doble) {
            if (super.mouseClicked(e, doble)) return true;
            int[] m = medidas(filas(), font);
            int px = Math.max(0, Math.min(x, width - (int) (m[0] * escala)));
            int py = Math.max(0, Math.min(y, height - (int) (m[1] * escala)));
            if (e.button() == 0 && e.x() >= px && e.x() <= px + m[0] * escala
                    && e.y() >= py && e.y() <= py + m[1] * escala) {
                arrastrando = true;
                difX = e.x() - px;
                difY = e.y() - py;
                return true;
            }
            return false;
        }

        @Override
        public boolean mouseDragged(MouseButtonEvent e, double dx, double dy) {
            if (!arrastrando) return super.mouseDragged(e, dx, dy);
            x = Math.max(0, (int) (e.x() - difX));
            y = Math.max(0, (int) (e.y() - difY));
            return true;
        }

        @Override
        public boolean mouseReleased(MouseButtonEvent e) {
            if (arrastrando) {
                arrastrando = false;
                guardar();
                return true;
            }
            return super.mouseReleased(e);
        }

        @Override
        public boolean mouseScrolled(double mx, double my, double sx, double sy) {
            escala = Math.max(5, Math.min(20, Math.round(escala * 10) + (int) Math.signum(sy))) / 10f;
            guardar();
            rebuildWidgets();
            return true;
        }

        @Override
        public boolean isPauseScreen() {
            return false;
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
            tema = Math.floorMod(Integer.parseInt(p.getProperty("tema", "0")), TEMAS.length);
            opacidad = Integer.parseInt(p.getProperty("opacidad", "70"));
            escala = Float.parseFloat(p.getProperty("escala", "1.0"));
            borde = Boolean.parseBoolean(p.getProperty("borde", "true"));
            String filasVisibles = p.getProperty("filas", "11111");
            for (int i = 0; i < 5 && i < filasVisibles.length(); i++) ver[i] = filasVisibles.charAt(i) == '1';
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
        p.setProperty("tema", String.valueOf(tema));
        p.setProperty("opacidad", String.valueOf(opacidad));
        p.setProperty("escala", String.valueOf(escala));
        p.setProperty("borde", String.valueOf(borde));
        StringBuilder filasVisibles = new StringBuilder();
        for (boolean b : ver) filasVisibles.append(b ? '1' : '0');
        p.setProperty("filas", filasVisibles.toString());
        p.setProperty("hoy", String.valueOf(hoy));
        try (Writer w = Files.newBufferedWriter(archivo)) {
            p.store(w, "Orbes HUD");
        } catch (IOException e) {
            System.err.println("[OrbesHud] No se pudo guardar: " + e.getMessage());
        }
    }
}
