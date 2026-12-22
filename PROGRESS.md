# JarGlass — İlerleme

Yeni oturum buradan devam eder. Dal: `gelistirme` (push yapılmadı). Ekran görüntüleri: `ui-shots/` (git dışı; yerel yol içerebiliyor).

## Durum

| Faz | Durum |
|---|---|
| 0 Keşif | bitti |
| 1 Arayüz | bitti, kullanıcı onayı bekleniyor |
| 2-10 | başlamadı |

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

## Faz 1 — biten

- **1A** Parçacık/şimşek geçişi, fırtına tuvali, `effects.*`, `identity3d.js`, `motion.css`, `theme.css` silindi. Kaynakta kalıntı yok (grep boş). Sonuç ekranı artık ~16 sn beklemeden açılıyor.
- **1B** `renderer/scene.js`: Three.js r169 (yerel, zaten projedeydi). Kalite Kapalı/Düşük/Yüksek; kart yetişmezse 4 basamakta düşer; odak yokken, kod okunurken, hareket kapalıyken durur; WebGL yoksa sabit zemin.
- **1C** Gerçek yan menü. Kök neden: `@media` kurallarının yazıları `display:none` yapması + gizli taşma.
- **1D** `renderer/tokens.css` tek değişken dosyası, koyu/açık/sistem teması, ortak boş/yükleniyor/hata kartları, `renderer/search.js` (Ctrl+F, Ctrl+Shift+F), kısayollar.
- Yukarıdaki tablodan kapananlar: 2, 3, 4, 5, 13, 14.

### Ölçümler
- Etiketler: 7 sayfa x 3 boyut x %100/125/150, boşta ve decompile sürerken, 882 kontrol, 0 hata (koyu ve açık). En düşük menü kontrastı 9,48:1.
- Sahne: 60 FPS (geliştirme bilgisayarı; zayıf ekran kartında denenmedi). CPU payı kapalıya göre yaklaşık +0,5 ile +1,5 puan (12 çekirdeğin toplamı üzerinden).
- Decompile süresi (gson, 6'şar koşu, ortalama): sahne kapalı 9,76 sn, Yüksek 10,27 sn. Fark 0,5 sn (%5); koşular 8,4–11,6 sn arasında dalgalandığı için kesin değil, "hiç yavaşlatmıyor" denemez.
- Motor testleri 38/38.

### Araç
`npx electron scripts/ui-check/run.cjs scripts/ui-check/etiketler.cjs <çıktı>` (`JARGLASS_TEST_JAR`) ve `kisayollar.cjs` (`JARGLASS_TEST_SRC` = gson çıktı klasörü).

## Bilinen hatalar (Faz 1'de görüldü, sonraki fazlara)
- 1. madde (jar kodunun çalıştırılması) duruyor. Faz 2'den önce yapılması önerilir.
- İptal edilen iş yarım `-src` klasörü bırakıyor, sonraki çıktı `-src-2` oluyor (Faz 2).
- Kesik/bozuk JAR'dan kurtarılan sınıflar gösteriliyor ama "dosya eksik" uyarısı yok (Faz 4).
- "Kalan süre" tahmini tutarsız, %65'te "~0 sn" diyebiliyor (Faz 2).
- Güvenlik raporu, çözülecek bir şey yokken "%100" yazıyor (Faz 6).
- Aynı JAR'ın çıktısı koşular arasında küçük fark gösteriyor (onarılan 10/12, zip boyutu) (Faz 3).
- Kurulum paketi bu fazda üretilip denenmedi; müzik oynatıcısı gerçek şarkıyla denenmedi.

Sıradaki adım: onay sonrası önce 1. madde, sonra Faz 2.
