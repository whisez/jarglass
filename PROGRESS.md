# JarGlass — İlerleme

Yeni oturum buradan devam eder. Dal: `gelistirme` (push yapılmadı). Ekran görüntüleri: `ui-shots/` (git dışı; yerel yol içerebiliyor).

## Durum

| Faz | Durum |
|---|---|
| 0 Keşif | bitti |
| 1 Arayüz | sürüyor |
| 2-10 | başlamadı, Faz 1 onayı bekleniyor |

## Faz 0 — bulgular

### Yapı ve akış
- `electron/main.js`: pencere, IPC, Java süreci. `electron/preload.js`: `window.jg` köprüsü. `renderer/`: derlemesiz HTML/CSS/JS. `engine/src`: Java 17 motoru, tek fat jar.
- Electron → Java: her komut ayrı `java -jar engine.jar <komut>` süreci (`main.js` `runEngine`). Java stdout'a satır başına bir JSON yazar (`Out.java`), main bunu `engine:event` ile arayüze iletir.
- Decompile akışı (`DecompileJob.run`): JAR belleğe okunur → analiz → eşleme → akıllı isim → birimler (iç içe / multi-release) → deobf + remap, geçici jar → Vineflower 1.12 → onarım (Vineflower 1.10 → CFR → Procyon → try/catch'siz CFR → JD-Core) → kaynak dosyalar → rapor → zip.
- Tema: `styles.css` üstüne `theme.css` ve `motion.css` biniyordu; renkler dağınık `rgba(255,255,255,…)`.
- "Yan menü" kodda yoktu: menü üst çubuktaydı (`.topnav`), eski yan menü (`.rail`) `display:none` idi.

### Hatalar ve darboğazlar

| # | Yer | Sorun | Etki | Zorluk | Risk |
|---|---|---|---|---|---|
| 1 | `deobf/ZkmKeySolver.java:132-183`, `deobf/AllatoriAndCleanupPass.java:534,50`, `deobf/ZkmTransformer.java:197,489,873` | **İncelenen jar'ın kodu gerçekten çalıştırılıyor** (defineClass + invoke, `<clinit>` dahil). İzin listesi var ama gerçek izolasyon değil; sonsuz döngüye karşı süre sınırı da yok | çok yüksek | orta | yüksek |
| 2 | `styles.css:371`, `theme.css:115` | Dar pencerede / yüksek Windows ölçeğinde menü yazıları `display:none` | yüksek | düşük | düşük |
| 3 | `styles.css:369` | Menü taşınca gizli kaydırma çubuğuyla kırpılıyor; decompile sırasında durum metni menüyü sıkıştırıyor | yüksek | düşük | düşük |
| 4 | `app.js:108,222,688,1302` | 100.000 parçacık + şimşek geçişi, sonucu ~16 sn geciktiriyor | yüksek | düşük | düşük |
| 5 | `media.js:292-295` | Her karede `<html>` üstüne 4 CSS değişkeni yazılıyor, tüm sayfanın stili yeniden hesaplanıyor | orta | düşük | düşük |
| 6 | `JarContents.java:44,52,80` | Tüm jar sınırsız belleğe okunuyor: zip bomb koruması yok | yüksek | orta | orta |
| 7 | `main.js:76` | `ExitOnOutOfMemoryError`: tek OOM bütün işi öldürüyor, yazılan kaynaklar "başarısız" sayılıyor | yüksek | orta | orta |
| 8 | `DecompileJob.java:845,858` | Vineflower'da yalnız metot süresi (30 sn) var; sınıf/birim düzeyinde süre sınırı yok | yüksek | orta | orta |
| 9 | `DecompileJob.java:213` | İptal `taskkill /F`; `finally` çalışmaz, `%TEMP%/jarglass-*` kalır | orta | düşük | düşük |
| 10 | `main.js:240` | Java yalnız `window-all-closed` ile kapatılıyor; ana süreç çökerse java.exe kalır (emin değilim, Faz 4'te denenecek) | orta | orta | düşük |
| 11 | `main.js:505-506` | `shell:open` / `shell:show` var olan her yolu açıyor | orta | düşük | düşük |
| 12 | `main.js:493,496` | Dosya okuma senkron, büyük dosyada pencereyi dondurur | orta | düşük | düşük |
| 13 | `main.js:415` | Ayarlar'da bellek değeri boş (`slice(5)`, 4 olmalı) | düşük | düşük | düşük |
| 14 | `index.html:108,134` | "4 decompiler" (5 motor var), "15 Katman" (varsayılan 18) | düşük | düşük | düşük |
| 15 | `jar-screens.js` envanter tablosu | 2000 sınıftan sonrası gösterilmiyor, sanal liste yok | orta | orta | düşük |

Önce ölçümü (gson 2.13.2, 203 sınıf): 22,0 sn, 13 metot onarıldı, 5 sınıf kısmi. Motor testleri: 38/38 geçti.

**Uyarı:** 1. madde "jar kodunu asla çalıştırma" kuralına aykırı. Düzeltilene kadar güvenilmeyen jar'da "Deobfuscation" kapalı tutulmalı; "Deobf + Güvenlik Tara" da aynı kodu kullanır. Faz 6 yerine Faz 2'den önce ele alınması önerilir.
