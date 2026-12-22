# JarGlass

JAR / Minecraft modlarından kaynak kodu çıkaran, gri glassmorphism arayüzlü Windows uygulaması.
Kendi JAR'ını çok katmanlı bir bytecode koruma hattından geçirme özelliği de dahildir.

## Ekran görüntüleri

| | |
|---|---|
| ![Ana ekran](docs/screenshots/ui-1-home.png) | ![Ayarlar](docs/screenshots/ui-3-settings.png) |
| ![JAR Koruma](docs/screenshots/protect-view.png) | ![Koruma ilerlemesi](docs/screenshots/protect-done.png) |
| ![Geçmiş](docs/screenshots/ui-4-history.png) | |

## Ne yapar

- **JAR'ı sürükle-bırak** (tek dosya, birden fazla dosya ya da bütün bir `mods` klasörü).
- **Analiz:** loader (Fabric, Quilt, Forge, NeoForge, eski Forge, Bukkit/Paper, Velocity, Bungee, normal Java), mod adı/sürümü/ikonu, Minecraft sürümü, isim şeması, mixin'ler, iç içe JAR'lar.
- **Gerçek isimler:** Minecraft'ın derlenmiş isimleri okunabilir isimlere çevrilir:
  - Fabric/Quilt `class_1234 / method_1234 / field_1234` → **Mojang** ya da **Yarn**
  - Forge 1.17–1.20.x `m_1234_ / f_1234_` → **Mojang**
  - Eski Forge 1.7–1.16 `func_1234_a / field_1234_a` → **MCP** (stable + snapshot birleştirilir)
  - Mixin hedefleri (refmap üzerinden), access widener ve access transformer dosyaları da çevrilir.
- **5 decompiler ile onarım:** Ana çıktı Vineflower 1.12. Çözülemeyen her *metot* Vineflower 1.10, CFR, Procyon ve JD-Core ile yeniden denenir ve dosyaya yerleştirilir.
- **Derleyici denetimi:** çıkan her dosya bellekte Java derleyicisinden geçirilir ve asıl bytecode ile karşılaştırılır (çağrı, sabit ve akış sırası; hiçbir şey çalıştırılmaz). Derlenmeyen ya da farklı iş yapan metot için diğer decompiler'ların çıktısı denenir. Uyan çıkmazsa metodun üstüne uyarı yazılır. Minecraft gibi yanında olmayan bir kütüphaneye bağlı dosyalar bu denetimden geçirilemez.
- LVT'si (yerel değişken isimleri) olmayan jar'larda `var1` yerine türlerden isim türetilir (`player`, `stack`…).
- **Akış karıştırması temizliği (decompile öncesi ASM geçişi):** ZKM tarzı sahte `try/catch` (kimlik fonksiyonuyla yeniden fırlatma) blokları, protector bayrağına bağlı sahte koşullar, artık şifre çözücü yardımcılar, kullanılmayan havuz alanları (`String[] a`, `long[] b`, `Integer[] c`…) ve `static {}` içindeki şifre çözme döngüleri kaldırılır; `a(int,long)` tarzı sayı çözücüler sabite katlanır. Her adım anlamı korumayı kanıtlayabildiği yerde uygulanır.
- Onarımda eklenen metotların import çakışmaları tam nitelikli adlarla çözülür; derlenemeyen yedek çıktılar (`** GOTO`, rakamla başlayan değişkenler) kabul edilmez.
- **Fabric projesi:** `build.gradle`, `fabric.mod.json`'daki `fabricloader` minimum sürümünü, `fabric-api` bağımlılığını (Minecraft sürümüne uygun en yeni sürüm), `accessWidener` dosyasını, güncel Loom'u ve iç içe jar'lar için `include`'u kullanır.
- **Sanal makine koruması (Radon VM):** `radon.vm` içindeki sanal komut akışı okunur ve tip çıkarımıyla gerçek JVM bytecode'una geri çevrilir (try/catch, `new`, alan/metot erişimleri dahil); çevrilemeyen metot olduğu gibi bırakılır.
- **Koruma çözme:** şifreli metinler ve gizlenmiş sayılar, jar'ın kodu hiç çalıştırılmadan, izole bir bytecode yorumlayıcısında (dosya/ağ/yansıma erişimi yok, adım sınırlı) geri açılır. Allatori, Bozar, ZKM, Branchlock ve DashO tarzı şifreleme, bozuk ZIP yapıları ve sahte `synthetic/bridge` bayrakları desteklenir.
- Jar-in-Jar / JarJar, multi-release sınıflar, Windows'ta yazılamayan dosya adları (CON, AUX, büyük/küçük harf çakışmaları) güvenle ele alınır.
- Çıktı Gradle düzeninde: `src/main/java`, `src/main/resources`, `nested/<jar>/…`, `DECOMPILE_REPORT.md`, isteğe bağlı `.zip`.
- **Kod Gezgini:** sekmeler, geri/ileri, tanıma git (`F12` / `Ctrl+tık`), kullanımlar (`Shift+F12`), kaynak ile bytecode ya da başka bir motorun çıktısı yan yana (`Ctrl+B`), dosya/metin/sınıf/metot/alan/metin sabiti araması (regex dahil), dosya ve paket dışa aktarma.
- **Sürüm karşılaştırma:** JAR Analizi ekranında iki JAR'ın eklenen, silinen ve değişen sınıfları, üyeleri ve satır farkı.
- Arayüz: sayfa geçişleri, kartların sırayla gelişi, bildirimler. **Ayarlar → Arayüz ve animasyon** bölümünden süre ayarlanır (Kapalı / Hızlı / Normal / Yavaş ya da 0–3x kaydırıcı) ve hareketli arka plan kapatılabilir.
- **JAR Analizi ekranı:** bir JAR'ı (ve iç içe/shaded jar'larını) hiç çıkarmadan tarayan envanter — paket/sınıf listesi (erişim, üst sınıf, arayüzler, metot/alan sayısı, boyut), kaynak dosyaları, manifest ana nitelikleri; birden fazla arşivde aynı isimle bulunan sınıfları ("çakışan sınıf") ve JAR içinde ya da bilinen JDK/kütüphane paketlerinde bulunamayan üst sınıf/arayüz referanslarını ("çözülemeyen üst tip") ayrıca listeler.
- **Bytecode Inspector:** ASM `ClassNode`/`Textifier` tabanlı sınıf görünümü — alanlar (sabit değer, imza, anotasyon), metotlar (erişim, exceptions, local variable table, try/catch tablosu, instruction sayısı ve insan-okunur instruction listesi), tekilleştirilmiş `invokedynamic` bootstrap metot listesi. JAR Analizi ekranındaki sınıf tablosundan bir modal olarak açılır.
- **Benchmark Lab:** 8 gerçek fixture sınıfı (lambda, anonim sınıf, inner/static nested sınıf, generics+wildcard, record, enum+switch expression, try-with-resources+multi-catch, sentetik bridge metot) üzerinde Vineflower/CFR/Procyon/JD-Core'u gerçekten çalıştırıp `SourceValidationEngine`/`MethodSplicer` ile doğrulayan karşılaştırma ekranı (motor başına ok/kısmi/hatalı/yok sayıları).
- **Mapping Manager / Eşleme ekranı:** gerçek bir eşleme setini (Mojang/Yarn/MCP) indirip özetler (sınıf/metot/alan sayısı, örnek sınıf eşlemeleri) ve aynı kaynak isim uzayından iki hedefi karşılaştırarak hangi sınıfların aynı/farklı okunabilir isme sahip olduğunu gösterir.
- **Kalite Raporu:** JavaParser tabanlı Source Validation Engine, her kaydedilen `.java` dosyasını parse ederek SYNTAX_VALID / PARTIAL_RECOVERY / SYNTAX_INVALID / UNVERIFIED olarak sınıflandırır, yinelenen metot imzalarını arar ve açıklanabilir 0-100 kalite skoru (sınıf kurtarma %40, metot kurtarma %40, sözdizimi geçerliliği %20) üretir; sonuç `KALITE_RAPORU.md`'ye yazılır.
- Çözülemeyen metotlar için `AI_YARDIM.md` oluşturulur: ilgili metotların bytecode dökümüyle birlikte, bir AI'dan yardım istemeye hazır bir özet içerir.
- Ana ekranda, WebGL destekliyorsa Three.js ile render edilen, yavaşça dönen yarı saydam camsı bir küp (3D kimlik elementi) — içinde gerçek bir "sınıf yapısı" grafiği (düğümler = alan/metot, kenarlar = referans) taşır; WebGL yoksa veya başarısız olursa statik 2D ikona döner.
- **Ayarlar → Kompakt gezinme:** üst menüyü kalıcı olarak ikon-only yapan aç/kapa anahtarı.

## Kurulum

`dist/JarGlass-Setup-1.0.0.exe` dosyasını çalıştır. Java gerekmez (uygulamanın içinde gömülü).
Kurmadan denemek için: `dist/win-unpacked/JarGlass.exe`.

## Geliştirme

Gerekenler: JDK 17+ (jlink için JDK), Node.js 20+.

```bash
npm install
npm run dev        # motoru derler ve uygulamayı açar
npm run dist       # motor + gömülü JRE + Windows kurulum dosyası
npm run test:engine   # JUnit 5 regresyon testleri
npm run bench         # çıktı kalitesi, süre ve RAM ölçümü; kayıtlı tabanla karşılaştırır
```

Ölçüm, örnek jar'ları motora verip çıkan kaynakları motordan bağımsız bir denetleyiciyle puanlar: çözülen sınıf, hatalı metot,
yeniden derlenme, derlenen kodun aynı davranıp davranmadığı, süre ve en yüksek RAM. Set, tanımlar ve seçenekler: [bench/README.md](bench/README.md).

Yapı:

- `engine/src` — Java motoru (analiz, eşleme, yeniden adlandırma, decompile, onarım, rapor)
- `engine/lib` — Vineflower 1.12, CFR, Procyon, ASM, Gson (fat jar'a gömülür)
- `engine/legacy` — Vineflower 1.10.1 (ayrı JVM'de onarım için)
- `electron/` — ana süreç + preload
- `renderer/` — arayüz (HTML/CSS/JS)
- `scripts/` — motor, JRE ve ikon üretim betikleri
- `bench/` — ölçüm: örnek programlar, örnek jar'lar, denetleyici ve taban sonuçlar

Motor tek başına da kullanılabilir:

```bash
java -jar engine/build/engine.jar analyze mod.jar
```

## Üçüncü taraf bileşenler

Vineflower, CFR ve Procyon derleme sırasında küçük bir değişiklikle paketlenir: takılan işi durdurabilmek için döngülerine durdurma noktası eklenir (`scripts/build-engine.mjs`). JD-Core değiştirilmez. Bileşenlerin lisansları kendi projelerindedir.
