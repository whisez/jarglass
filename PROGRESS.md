# JarGlass — İlerleme

Yeni oturum buradan devam eder. Dal: `gelistirme` (push yapılmadı). Ekran görüntüleri: `ui-shots/` (git dışı; yerel yol içerebiliyor).

## Durum

| Faz | Durum |
|---|---|
| 0 Keşif | bitti |
| 1 Arayüz | bitti |
| Ara iş: jar kodu çalıştırılmıyor | bitti |
| 2 Çalışma ekranı | bitti, kullanıcı onayı bekleniyor |
| 3-10 | başlamadı |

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

**1. madde kapandı** (aşağıda "Ara iş").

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

## Ara iş — jar kodu artık çalıştırılmıyor

- Deobf'taki bütün `defineClass`/`invoke` yolları kaldırıldı. Şifre çözme `Sandbox` → `Emulator` yorumlayıcısında yapılır; dosya, ağ, yansıma yok; toplam adım ve bellek sınırı var.
- Kanıt: `StaticOnlyTest` eski motorda 3 testte kaldı (jar kodu System property yazabiliyordu), yeni motorda geçiyor. gson ve JarGlass ile korunmuş gson çıktısı eski motorla satır satır aynı (`diff -rq`: 0 fark).
- Javac'ın erişim kurucuları (`Outer(args, Outer$1)`) yanlışlıkla görünür yapılıyordu; `<unrepresentable>` hatasının kök nedeni buydu. gson: onarılan 13 metot → 0, kısmi 5 sınıf → 0.
- Süre (gson, tek başına, dönüşümlü 3'er koşu): eski 6,6–6,9 sn, yeni 3,2–3,3 sn.

## Faz 2 — biten

- **İlerleme:** yazılan/kalan dosya sayısı, geçen süre. Kalan süre yalnız yazma hızından, yeterli örnek varken gösterilir.
- **İptal ve kapatma:** yarım çıktı ve geçici klasör silinir. Motor çökerse yazılabilen kaynaklar silinmez, "Yazılabilen kaynakları aç" çıkar.
- **Gezgin** (`renderer/explorer.js`): sanal ağaç, sekmeler (tek tık önizleme, çift tık kalıcı), geri/ileri, tanıma git (F12, Ctrl+tık), kullanımlar (Shift+F12), sağ tık menüsü, dosya/paket dışa aktarma.
- **Yan yana** (Ctrl+B): bytecode ya da Vineflower 1.10 / CFR / Procyon / JD-Core çıktısı; tıklanan metoda kayar.
- **Arama:** dosya, kaynak metni, sınıf, metot, alan, metin sabiti; regex ve harf duyarlılığı. Ayrı iş parçacığında, 20 sn sınırlı.
- **JAR Analizi:** 2.000 sınıf sınırı kalktı; iki sürüm karşılaştırması ve sınıf bazında satır farkı.
- **Son projeler** ana ekranda.
- **Güvenlik:** IPC yalnız kendi penceremizden ve doğrulanmış değerlerle; `shell:open/show` yalnız çıktı klasörlerinde.
- Çıktı klasöründe gizli `.jarglass` ve `.jarglass.d/` (tanım/kullanım dizini) oluşur; zip'e girmez. Bu dizini olmayan eski çıktılar açılır ama tanım/kullanım/bytecode için yeniden çıkarmak gerekir.
- Yukarıdaki tablodan kapananlar: 1, 9, 11, 12, 15.

### Doğrulama
- Motor testleri 50/50, `npm run test:app` 10/10.
- `scripts/ui-check/gezgin.cjs`: `PART=gezgin` 31 kontrol (koyu, açık ve karartılmış kopyada), `PART=iptal` (12.000 sınıflık yapay jar), `PART=ek` (dışa aktarma, fark, motorun öldürülmesi). Hepsi geçti. `etiketler.cjs` 882 kontrol, 0 hata; `kisayollar.cjs` 19/19.
- Paketlenmiş klasör (`electron-builder --win dir`) açıldı; asar içindeki arama işçisi ve gömülü Java çalıştı. NSIS kurulum dosyası üretilmedi.

## Bilinen hatalar (sonraki fazlara)
- Tanıma git kaynak metninden tip çıkarır; tipi bulamazsa aday listesi gösterir. "Obfuscated adları yeniden adlandır" açıkken üye adları dizinle uyuşmayabilir (denenmedi).
- gson çıktısı hâlâ derlenmiyor: 17 tip hatası, çoğu generic çıkarımı (Faz 5/8).
- Kesik/bozuk JAR'dan kurtarılan sınıflar gösteriliyor ama "dosya eksik" uyarısı yok (Faz 4).
- Zip bomb sınırı, sınıf düzeyinde süre sınırı ve `ExitOnOutOfMemoryError` duruyor (Faz 4).
- Güvenlik raporu, çözülecek bir şey yokken "%100" yazıyor (Faz 6).
- Koşular arası küçük çıktı farkı araştırılmadı (Faz 3).
- Yalnız gson ve yapay jar'larla denendi; gerçek bir Minecraft moduyla Faz 2 ekranları denenmedi. Müzik oynatıcısı gerçek şarkıyla denenmedi.

Sıradaki adım: onay sonrası Faz 3 (ölçüm seti ve tek komutluk benchmark).
