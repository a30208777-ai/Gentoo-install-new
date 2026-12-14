package br.gsd.baixador;

import java.util.HashMap;
import java.util.Map;

/**
 * Teclas físicas (scancodes XT) para o QEMU, igual ao start.py: o app manda a tecla física e o
 * Gentoo traduz com o layout dele (ABNT2), então ":" "#" "ç" e acentos saem certos.
 */
final class Teclado {

    /** Teclas especiais pelo nome do navegador (KeyboardEvent.key) -> scancode XT. */
    static final Map<String, Integer> XT = new HashMap<>();
    /** Teclas especiais -> keysym X11 (vai junto, e serve de reserva sem teclas físicas). */
    static final Map<String, Integer> KEYSYM = new HashMap<>();

    static {
        Object[][] xt = {{"Escape", 0x01}, {"Backspace", 0x0E}, {"Tab", 0x0F}, {"Enter", 0x1C},
                {"Control", 0x1D}, {"Shift", 0x2A}, {"Alt", 0x38}, {" ", 0x39}, {"AltGraph", 0xB8},
                {"Home", 0xC7}, {"ArrowUp", 0xC8}, {"PageUp", 0xC9}, {"ArrowLeft", 0xCB},
                {"ArrowRight", 0xCD}, {"End", 0xCF}, {"ArrowDown", 0xD0}, {"PageDown", 0xD1},
                {"Insert", 0xD2}, {"Delete", 0xD3}, {"Meta", 0xDB}, {"Super", 0xDB},
                {"F11", 0x57}, {"F12", 0x58}};
        for (Object[] p : xt) XT.put((String) p[0], (Integer) p[1]);
        for (int n = 1; n <= 10; n++) XT.put("F" + n, 0x3B + n - 1);

        Object[][] ks = {{"Backspace", 0xFF08}, {"Tab", 0xFF09}, {"Enter", 0xFF0D}, {"Escape", 0xFF1B},
                {"Delete", 0xFFFF}, {"Home", 0xFF50}, {"ArrowLeft", 0xFF51}, {"ArrowUp", 0xFF52},
                {"ArrowRight", 0xFF53}, {"ArrowDown", 0xFF54}, {"PageUp", 0xFF55}, {"PageDown", 0xFF56},
                {"End", 0xFF57}, {"Insert", 0xFF63}, {"Shift", 0xFFE1}, {"Control", 0xFFE3},
                {"Alt", 0xFFE9}, {"Meta", 0xFFEB}, {"Super", 0xFFEB}};
        for (Object[] p : ks) KEYSYM.put((String) p[0], (Integer) p[1]);
        for (int n = 1; n <= 12; n++) KEYSYM.put("F" + n, 0xFFBE + n - 1);
    }

    private Teclado() {
    }

    /** Caractere -> keysym X11 (Latin-1 é o próprio código; o resto, 0x01000000 + código). */
    static int keysym(int cp) {
        return cp >= 0x20 && cp <= 0xFF ? cp : 0x01000000 | cp;
    }

    static int keysymDe(String k) {
        Integer s = KEYSYM.get(k);
        if (s != null) return s;
        return k.codePointCount(0, k.length()) == 1 ? keysym(k.codePointAt(0)) : 0;
    }

    /** Um passo: tecla física + se precisa de Shift. */
    static final class Passo {
        final int code;
        final boolean shift;

        Passo(int code, boolean shift) {
            this.code = code;
            this.shift = shift;
        }
    }

    /** caractere -> passos (acentos viram tecla morta + letra). layout: "br" (ABNT2) ou "us". */
    static Map<String, Passo[]> mapa(String layout) {
        Map<String, Passo[]> m = new HashMap<>();
        String linha1 = "qwertyuiop", linha2 = "asdfghjkl", linha3 = "zxcvbnm";
        for (int i = 0; i < linha1.length(); i++) tecla(m, 0x10 + i, linha1.charAt(i));
        for (int i = 0; i < linha2.length(); i++) tecla(m, 0x1E + i, linha2.charAt(i));
        for (int i = 0; i < linha3.length(); i++) tecla(m, 0x2C + i, linha3.charAt(i));
        poe(m, " ", 0x39, false);
        if ("us".equals(layout)) {
            numeros(m, "!@#$%^&*()");
            Object[][] us = {{0x29, "`", "~"}, {0x0C, "-", "_"}, {0x0D, "=", "+"}, {0x1A, "[", "{"},
                    {0x1B, "]", "}"}, {0x2B, "\\", "|"}, {0x27, ";", ":"}, {0x28, "'", "\""},
                    {0x33, ",", "<"}, {0x34, ".", ">"}, {0x35, "/", "?"}};
            for (Object[] t : us) par(m, (Integer) t[0], (String) t[1], (String) t[2]);
            return m;
        }
        // ABNT2: teclas mortas ´ ` (0x1A), ~ ^ (0x28) e ¨ (Shift+6)
        numeros(m, "!@#$%\0&*()");
        Object[][] br = {{0x29, "'", "\""}, {0x0C, "-", "_"}, {0x0D, "=", "+"}, {0x1B, "[", "{"},
                {0x2B, "]", "}"}, {0x56, "\\", "|"}, {0x27, "ç", "Ç"}, {0x33, ",", "<"},
                {0x34, ".", ">"}, {0x35, ";", ":"}, {0x73, "/", "?"}};
        for (Object[] t : br) par(m, (Integer) t[0], (String) t[1], (String) t[2]);
        Object[][] mortas = {{"´", 0x1A, false, "áéíóúÁÉÍÓÚ"}, {"`", 0x1A, true, "àèìòùÀÈÌÒÙ"},
                {"~", 0x28, false, "ãõñÃÕÑ"}, {"^", 0x28, true, "âêîôûÂÊÎÔÛ"},
                {"¨", 0x07, true, "äëïöüÄËÏÖÜ"}};
        String com = "áéíóúàèìòùãõñâêîôûäëïöü", sem = "aeiouaeiouaonaeiouaeiou";
        for (Object[] d : mortas) {
            Passo morta = new Passo((Integer) d[1], (Boolean) d[2]);
            for (char ch : ((String) d[3]).toCharArray()) {
                char minusc = Character.toLowerCase(ch);
                char base = sem.charAt(com.indexOf(minusc));
                Passo letra = m.get(String.valueOf(Character.isUpperCase(ch) ? Character.toUpperCase(base) : base))[0];
                m.put(String.valueOf(ch), new Passo[]{morta, letra});
            }
            m.put((String) d[0], new Passo[]{morta, new Passo(0x39, false)}); // o acento sozinho
        }
        return m;
    }

    private static void tecla(Map<String, Passo[]> m, int code, char letra) {
        poe(m, String.valueOf(letra), code, false);
        poe(m, String.valueOf(Character.toUpperCase(letra)), code, true);
    }

    private static void numeros(Map<String, Passo[]> m, String comShift) {
        String n = "1234567890";
        for (int i = 0; i < 10; i++) {
            poe(m, String.valueOf(n.charAt(i)), 0x02 + i, false);
            if (comShift.charAt(i) != '\0') poe(m, String.valueOf(comShift.charAt(i)), 0x02 + i, true);
        }
    }

    private static void par(Map<String, Passo[]> m, int code, String normal, String shift) {
        poe(m, normal, code, false);
        poe(m, shift, code, true);
    }

    private static void poe(Map<String, Passo[]> m, String ch, int code, boolean shift) {
        if (!m.containsKey(ch)) m.put(ch, new Passo[]{new Passo(code, shift)});
    }
}
