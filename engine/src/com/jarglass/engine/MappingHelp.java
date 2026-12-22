package com.jarglass.engine;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Says in plain words why Minecraft names could not be fetched and what to do about it. */
final class MappingHelp {
    private MappingHelp() {}

    private static final Pattern HTTP = Pattern.compile("HTTP (\\d{3})");

    static String explain(Throwable error, String version, String namespace) {
        String what = version == null ? "Minecraft eşlemesi" : "Minecraft " + version + " eşlemesi";
        String left = " Kodda " + switch (namespace) {
            case "intermediary" -> "class_1234, method_1234";
            case "srg" -> "m_1234_, f_1234_";
            default -> "func_1234_a, field_1234_b";
        } + " gibi ara isimler kaldı. ";
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof java.net.UnknownHostException || t instanceof java.net.ConnectException || t instanceof java.net.NoRouteToHostException
                    || t instanceof java.net.SocketException || t instanceof java.net.SocketTimeoutException || t instanceof javax.net.ssl.SSLException)
                return what + " önbellekte yok ve internete ulaşılamıyor." + left + "Bağlanıp JAR'ı yeniden çıkar; eşleme bir kez iner, sonra internetsiz de kullanılır.";
            Matcher m = HTTP.matcher(String.valueOf(t.getMessage()));
            if (!m.find()) continue;
            if (m.group(1).equals("404")) break;
            return what + " indirilemedi: sunucu " + m.group(1) + " hatası verdi." + left + "Biraz sonra yeniden dene.";
        }
        String m = String.valueOf(error.getMessage());
        boolean none = m.contains("HTTP 404") || m.contains("yok: ") || m.contains("yayınlanmamış") || m.contains("bulunamadı") || m.contains("belirlenemedi");
        return none ? what + " yayınlanmamış." + left + "Seçeneklerden doğru Minecraft sürümünü yaz ya da başka bir eşleme seç."
                : what + " kullanılamadı (" + m + ")." + left + "Ayarlardan önbelleği temizleyip yeniden dene.";
    }
}
