# JarGlass — İlerleme

Yeni oturum buradan devam eder. Dal: `gelistirme` (push yapılmadı). Ekran görüntüleri: `ui-shots/` (git dışı; yerel yol içerebiliyor).

## Durum

| Faz | Durum |
|---|---|
| 0 Keşif | bitti |
| 1 Arayüz | bitti |
| Ara iş: jar kodu çalıştırılmıyor | bitti |
| 2 Çalışma ekranı | bitti |
| 3 Ölçüm | bitti |
| 4 Sağlamlık | bitti |
| 5 Decompiler zinciri | bitti |
| 6 Deobfuscation | bitti |
| 7 İsimler ve Minecraft | bitti |
| 8 Çıktı | bitti; Forge/NeoForge derlemesi doğrulanmadı |
| 9 Hız | kısmen; büyük jar hâlâ yavaş |
| 10 Kapanış | bitti |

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

## Faz 3 — biten

- **Tek komut:** `npm run bench` (hızlı set, ~1 dk) ve `npm run bench:tam`. Ölçülerin tanımı ve seçenekler: `bench/README.md`.
- **Set:** 12 küçük jar, 3 büyük kitaplık, isteğe bağlı yerel jar'lar. Örnek programların kaynağı `bench/fixtures`; Minecraft/Fabric/Forge tarafı elle yazılmış boş tanımlar, oyundan dosya alınmadı.
- **Denetleyici** (`bench/tools/Check.java`) motorun söylediğine bakmaz: javac + bytecode karşılaştırması + kendi test programlarımızı çözümden önce ve sonra çalıştırıp satır karşılaştırma. İncelenen jar'ların kodu yine çalıştırılmaz.
- **Denetleyicinin sınavı:** `npm run test:bench`, 15 senaryo / 127 kontrol. Özgün kaynaklar %100 alıyor, bilerek bozulan kopyalarda tam o hata bulunuyor.
- JVM ayarları `electron/java-args.js` dosyasına taşındı; uygulama ve ölçüm aynı ayarları kullanıyor.

**Taban** (Faz 2 sonu motoru, Java 25, `-Xmx4g`; süre ve RAM ortanca):

| Jar | Çözülen sınıf | Hatalı metot | Yeniden derlenen | Aynı davranış | Süre | RAM |
|---|---|---|---|---|---|---|
| duz | 21/21 (%100,0) | 2/262 (%0,8) | 19/21 (%90,5) | 105/116 | 2,3 sn | 374 MB |
| modern | 17/19 (%89,5) | 13/302 (%4,3) | 11/19 (%57,9) | 88/91 | 5,3 sn | 499 MB |
| kotlin | 46/47 (%97,9) | 62/343 (%18,1) | 15/47 (%31,9) | 68/68 | 5,4 sn | 445 MB |
| fabric | 21/22 (%95,5) | 3/124 (%2,4) | 19/22 (%86,4) | – | 5,6 sn | 452 MB |
| icice | 15/22 (%68,2) | 57/124 (%46,0) | 4/22 (%18,2) | – | 4,9 sn | 420 MB |
| forge | 13/13 (%100,0) | 0/59 (%0,0) | 13/13 (%100,0) | – | 2,1 sn | 364 MB |
| adsiz | 79/82 (%96,3) | 106/341 (%31,1) | 14/82 (%17,1) | 114/116 | 2,8 sn | 387 MB |
| korumali | 1/22 (%4,5) | 411/412 (%99,8) | 1/22 (%4,5) | 43/113 | 18,6 sn | 1762 MB |
| kasa | 0/21 (%0,0) | 262/262 (%100,0) | – | 0/113 | 1,6 sn | 266 MB |
| bozuk | 20/21 (%95,2) | 23/262 (%8,8) | 17/21 (%81,0) | – | 4,0 sn | 459 MB |
| kesik | 9/13 (%69,2) | 26/168 (%15,5) | 8/10 (%80,0) | – | 2,7 sn | 415 MB |
| gson | 79/79 (%100,0) | 16/921 (%1,7) | 66/79 (%83,5) | – | 4,5 sn | 601 MB |
| jdcore | 396/396 (%100,0) | 13/3719 (%0,3) | 384/396 (%97,0) | – | 11,1 sn | 1757 MB |
| javaparser | 556/558 (%99,6) | 138/8218 (%1,7) | 537/558 (%96,2) | – | 18,7 sn | 2003 MB |
| buyuk | 2793/2795 (%99,9) | 355/32750 (%1,1) | 2595/2770 (%93,7), 25 ölçülemez | – | 99,7 sn | 2878 MB |
| fabric-api | 929/929 (%100,0) | 3/5290 (%0,1) | 84/127 (%66,1), 802 ölçülemez | – | 32,1 sn | 585 MB |
| kotlin-meta | 203/205 (%99,0) | 295/3733 (%7,9) | 123/205 (%60,0) | – | 13,6 sn | 1203 MB |
| minecraft | 5007/5021 (%99,7) | 7920/67448 (%11,7) | 2506/4997 (%50,2), 24 ölçülemez | – | 234,9 sn | 4024 MB |

**Takılan yerlerin nedenleri** (çıktı ile özgün kaynak yan yana okunarak bulundu):

| Neden | Etki | Faz |
|---|---|---|
| Kodu yalnız iç içe jar'da olan modda isim şeması aranmıyor | icice 700, fabric-api 19.812 ham isim | 4/7 |
| Gizli `invokedynamic` çağrıları ve sayı havuzları çözülmüyor, rapor "kalan: 0" diyor | korumali 1/22 sınıf | 6 |
| Kasa (şifreli paket) açılamayınca başarı gibi raporlanıyor | kasa | 6 |
| Bir bozuk sınıf Vineflower'ı bütün jar için durduruyor | bozuk, kesik | 4 |
| `a`/`A`, `CON`, 224 harfli ad, `../` girdisi, sürüm 99 | bozuk 12/16 | 4 |
| `inlineClinitHelpers` temiz jar'da da çalışıp gerçek metodu `static {}` içine taşıyor | javaparser | 6 |
| Düşen tür dönüşümleri, genel tür çıkarımı, `super()` önündeki Kotlin kontrolleri | modern, gson, kotlin, minecraft | 5 |
| İç içe record kalıplı switch çözülemiyor | modern, fabric | 5 |
| Bitiş aşaması (rapor, zip) büyük jar'da sürenin dörtte biri ve üstü | buyuk, fabric-api | 9 |
| JarProtector: lambda içeren sınıfta `AbstractMethodError` (koruma tarafı, dokunulmadı) | korumali 113 satırdan 1'i | – |

## Bilinen hatalar (sonraki fazlara)
- Tanıma git kaynak metninden tip çıkarır; tipi bulamazsa aday listesi gösterir. "Obfuscated adları yeniden adlandır" açıkken üye adları dizinle uyuşmayabilir (denenmedi).
- gson çıktısı hâlâ derlenmiyor: 17 tip hatası, çoğu generic çıkarımı (Faz 5/8).
- Kesik/bozuk JAR'dan kurtarılan sınıflar gösteriliyor ama "dosya eksik" uyarısı yok (Faz 4).
- Zip bomb sınırı, sınıf düzeyinde süre sınırı ve `ExitOnOutOfMemoryError` duruyor (Faz 4).
- Güvenlik raporu, çözülecek bir şey yokken "%100" yazıyor (Faz 6).
- Yalnız gson ve yapay jar'larla denendi; gerçek bir Minecraft moduyla Faz 2 ekranları denenmedi. Müzik oynatıcısı gerçek şarkıyla denenmedi.

Sıradaki adım: onay sonrası Faz 4 (sağlamlık).

## Faz 4: sağlamlık

- Takılan sınıf gerçekten durdurulur. Vineflower'ın kendi süre sınırı `Thread.stop()` kullanıyordu ve Java 20+'da çalışmıyordu; derlemede Vineflower, CFR ve Procyon'a durdurma noktası ekleniyor.
- Tek kötü sınıf işi bitirmez, başka decompiler'a bırakılır. Bellek biterse, bellek ayrılamazsa ya da Java çökerse neden yazılır ve iş bir kez yeniden denenir.
- Uygulama kapanınca ya da öldürülünce `java.exe` kalmaz (eski Vineflower dahil; gerçek Electron'da denendi).
- Bozuk ve yarım arşiv, sahte ve aynı adlı girdi, zip slip, zip bombası, a/A, CON/AUX/NUL, 207 karakterlik Türkçe yol, iç içe jar (5 kat, 2000 adet) ve multi-release test edildi.
- "Java belleği" ayarı kaydedilip komut satırına geçiyor (`heapGb=4` → `-Xmx4g`).
- 34 JUnit ve 17 node testi eklendi.
- Emin olunmayan: 150 sn'lik sessizlik sınırının çok büyük jar'da yanlış alarm verip vermediği.

## Faz 5: akıllı decompiler zinciri

- `CompileRepair`: her dosya bellekte javac ile derlenir. Hatalı metot önce küçük düzeltmeyle (düşen tür dönüşümü, `super()` sırası), sonra CFR, Procyon, Vineflower 1.10 ve JD-Core çıktısıyla denenir. Derlenen hiçbir şey yüklenmez, çalıştırılmaz.
- `Twin`: yeniden derlenen metot asıl bytecode ile karşılaştırılır (çağrı, alan, sabit, koşul ve akış sırası). Farklıysa eşleşen aday aranır; bulunamazsa kaynağa "dikkat, bu metot asıl bytecode'dan farklı görünüyor" yazılır. Derlenen ama yanlış iş yapan aday reddedilir.
- CFR'ın kaybettiği `default: break döngü;` dalı (sonsuz döngü) geri konur; doğru olup olmadığına karşılaştırma karar verir.
- Hangi metodun hangi motordan, neden alındığı `DECOMPILE_REPORT.md` içinde.
- Paketteki JRE'ye `jdk.compiler` eklendi (68 → 82 MB). İndirme yok, yerel JDK'dan.
- 9 yeni birim testi (toplam 59).

| Örnek (tek koşu, 2 GB yığın) | Hatalı metot | Yeniden derlenen | Aynı davranış |
|---|---|---|---|
| duz | 2 → 2 / 262 | 19 → 19 / 21 | 105 → 115 / 116 |
| modern | 13 → 11 / 302 | 11 → 12 / 19 | 88 → 91 / 91 |
| kotlin | 62 → 55 / 343 | 15 → 20 / 47 | 68 → 68 / 68 |
| adsiz | 106 → 54 / 341 | 14 → 49 / 82 | 114 → 111 / 116 (kalan fark enum adları, Faz 7) |

**Sınırlar:** Minecraft ya da Kotlin kütüphanesi yanında değilse derleyici o dosyaları ölçemez (fabric örneğinde 19/20, kotlin'de 35/52 dosya); bunlarda seçim eski puanlamayla yapılır. Küçük jar'da işlem 2-3 kat uzadı.

## Faz 6: deobfuscation

- 10 adım; sırası değişir, tek tek kapanır (Ayarlar). Sınıfı bozan adım o sınıf için geri alınır.
- Yeni adımlar: gizlenmiş çağrılar, sabit hesap ve sahte koşul, düzleştirilmiş akış, sabit adlı reflection, köprü metot adları.
- Sonuç ve tarama ekranında adım sonuçları, kapalı kasa uyarısı, "Gerek yok" ibaresi. Kasa kapalıysa kalite puanı 0.
- korumali (tek koşu, Faz 5 etkisi dahil): hatalı metot 180/363 → 6/283, yeniden derlenen 13/24 → 20/23, metin 207 → 214/216. Deobf sonrası sınıflar 113/113 aynı davranıyor. Bu sayılar yalnız Faz 6 dalındandı; birleşik motorda 12/283 ve 17/23 çıkıyor, farkın nedeni araştırılmadı.
- Temiz jar'larda (duz, gson, kotlin) hiçbir sınıf değişmiyor. 23 yeni birim testi.
- Sınırlar: yalnız Radon VM çözülür. Şifreli kasa açılamaz, çünkü jar kodu çalıştırılmaz. korumali'de 3 sınıf hâlâ derlenmiyor. Reflection adımı yalnız üretilmiş örnekle denendi.

## Faz 7: isimler ve Minecraft

- Enum sabit gövdeleri ve sabit adları her zaman geri konur; paket adıyla karışan sınıf, iç sınıf ve alanlar `a_` olur.
- "Karartılmış isimleri düzelt" açıkken adlar koddaki ipuçlarından gelir, ipucu yoksa sıra adı verilir; eski ve yeni adlar `AD_TABLOSU.tsv` dosyasındadır.
- Access widener, mixin config, refmap ve mod metadata içindeki adlar da çevrilir. Access transformer'da çalışma adı kalır, okunur ad yoruma yazılır.
- Mod bilgisi: bağımlılıklar, giriş noktaları, mixinler, access widener/transformer.
- Eşleme alınamazsa nedeni ve ne yapılacağı yazılır.
- Elle yeniden adlandırma (F2): derleyiciyle denetlenir, geri alınır, yeniden çıkarınca korunur. Kotlin kaynakları değişmez, listelenir.
- Ölçüm (adsiz, birleştirme öncesi motor): derlenen 49/82 → 67/78 (açıkken 66/78), aynı davranış 111/116 → 116/116. Sabit gövdeleri enum'a girdiği için payda küçüldü; denetim aracı buna göre değişti.

## Faz 8: çıktı

- Çıktı bir Gradle projesi: düz Java, Fabric, Forge, NeoForge. Sürümler mod dosyasından okunur; bilinmeyen boş kalır ve derleme açık bir mesajla durur.
- Bağımlılık tespiti, import düzeni, kod biçimi, iç içe ve çok sürümlü jar desteği.
- Düz Java projesi bütün olarak derlenir, hatalar rapora yazılır.
- `rapor.html` (tek dosya, internetsiz, açık/koyu) ve `rapor.json` (şema sürümü 1). Sonuç ekranında "Raporu aç".
- Gradle ile denendi: duz ve gson, birkaç satır elle düzeltilince derlendi. Fabric'te 20 dosyanın 17'si javac'ta hatasız.
- Doğrulanamadı: Fabric'in tam Gradle derlemesi, Forge ve NeoForge derlemesi (indirme gerekir). Kotlin sınıfları Java olarak yazılır ve çoğu derlenmez.

## Arayüz denetimi

- Bütün ekranlar gerçek Electron'da koyu/açık tema ve 900x600 / 1320x860 boyutlarında denendi (`scripts/ui-check/tur.cjs`).
- Sonuç ekranına derleyici denetimi satırı eklendi. "Bitince gezgini aç" ayarı artık çalışıyor; özet atlanmasın diye varsayılanı kapalı.
- Dar pencerede kaymayan Ayarlar, üst üste binen sonuç panelleri ve kaybolan klavye odağı düzeltildi.
- Belge görüntüleri `scripts/ui-check/belge.cjs` ile yenileniyor.
- Açık: koruma ekranında 18 katman seçilince bitişte "14 katman" yazıyor. Koruma tarafına dokunulmadı.

## İnceleme (hata avı)

- Güvenlik: `javac`, `-proc:none` ile bile sınıf yolundaki derleyici eklentisini yüklüyordu; "İç içe JAR'lar" kapalıyken jar'daki kod çalışabiliyordu. Kapatıldı, testi var (`StaticOnlyTest`). Yayımlanmış sürümde bu denetim yok.
- Önceki çıktının içinden açılan jar artık çıktı temizlenirken silinmiyor.
- Kendini katlayan ifade "sabit hesap" adımını kilitlemiyor.

## Faz 9: hız (kısmen)

- Onarımda her dosya decompiler sırasını kendi başına geçiyor; az sınıfta hepsi birlikte başlıyor, tekrarlanan ayrıştırmalar saklanıyor. Üretilen kaynaklar bire bir aynı.
- Art arda birer koşu, yüklü makine: duz 7,4 → 5,8 sn, modern 9,6 → 8,2, adsiz 8,6 → 8,8, javaparser 77,7 → 69,8, büyük jar (2795 sınıf) 222,8 → 214,0.
- Büyük jar'daki fark gürültü içinde: derleyici denetimi ve onarımı hâlâ yaklaşık 2 dakika. Sıradaki aday, onarım denemelerini grup halinde derlemek.

## Faz 10: kapanış

12 örnek jar, taban bf7dddd (4 GB, 3 koşu) ile son hal (3 GB, 1 koşu). Yığın farklı olduğu için süre ve RAM kabaca karşılaştırılır.

| | Önce | Sonra |
|---|---|---|
| Çözülen sınıf | 321/382 (%84,0) | 352/380 (%92,6) |
| Hatalı metot | 981/3580 (%27,4) | 370/3413 (%10,8) |
| Yeniden derlenen dosya | 187/358 (%52,2) | 292/358 (%81,6) |
| Aynı davranış | 418/617 | 501/617 |
| Süre | 59,7 sn | 94,3 sn |

- Kalan 370 hatalı metodun 262'si, 113 davranış farkının da tamamına yakını açılamayan şifreli kasadan (`kasa`).
- Kurulum derlendi. Paketlenmiş uygulama açılıp jar çıkardı (21/21, hata yok), ikinci kez açılınca tek pencere kaldı. Kurulum sihirbazı çalıştırılmadı.
- Eksik kütüphane iskeletleri (`stub` dalı, 9622b15) birleştirilmedi: çıkan kodu iyileştirmiyor, Fabric örneklerinde süreyi ve belleği yaklaşık ikiye katlıyor.

### Kalan sorunlar

- Büyük jar'larda süre: 2795 sınıf yaklaşık 3,5 dakika (başta 100 sn).
- Yalnız Radon sanal makinesi çözülür; anahtarı çalışırken oluşan şifreli kasa açılamaz.
- Kotlin sınıfları Java olarak yazılır, çoğu derlenmez.
- Forge, NeoForge ve tam Fabric Gradle derlemesi denenmedi (indirme gerekir).
- Karşılaştırma `true`/`false` dönüş farkını göremez; "fark görülmedi" birebir eşdeğerlik değildir.
- Eksik Minecraft kütüphanesine bağlı dosyalar derleyiciyle denetlenemez.
- JarProtector tarafı (dokunulmadı): bir lambda'yı bozuyor (`AbstractMethodError`, LruCache) ve 18 katman seçilince bitişte 14 yazıyor.
- Gerçek karartılmış bir mod ile denenmedi; bütün örnekler üretilmiş ya da açık kaynak.
