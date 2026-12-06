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
- **4 decompiler ile onarım:** Ana çıktı Vineflower 1.12. Çözülemeyen her *metot* tek tek Vineflower 1.10 → CFR → Procyon ile yeniden denenir ve dosyaya yerleştirilir.
- LVT'si (yerel değişken isimleri) olmayan jar'larda `var1` yerine türlerden isim türetilir (`player`, `stack`…).
- **Akış karıştırması temizliği (decompile öncesi ASM geçişi):** ZKM tarzı sahte `try/catch` (kimlik fonksiyonuyla yeniden fırlatma) blokları, protector bayrağına bağlı sahte koşullar, artık şifre çözücü yardımcılar, kullanılmayan havuz alanları (`String[] a`, `long[] b`, `Integer[] c`…) ve `static {}` içindeki şifre çözme döngüleri kaldırılır; `a(int,long)` tarzı sayı çözücüler sabite katlanır. Her adım anlamı korumayı kanıtlayabildiği yerde uygulanır.
- **Onarım zinciri:** Vineflower 1.12 → Vineflower 1.10 → CFR → Procyon → try/catch tablosu sadeleştirilmiş CFR. Eklenen metotların import çakışmaları tam nitelikli adlarla çözülür; derlenemeyen yedek çıktılar (`** GOTO`, rakamla başlayan değişkenler) kabul edilmez.
- **Fabric projesi:** `build.gradle`, `fabric.mod.json`'daki `fabricloader` minimum sürümünü, `fabric-api` bağımlılığını (Minecraft sürümüne uygun en yeni sürüm), `accessWidener` dosyasını, güncel Loom'u ve iç içe jar'lar için `include`'u kullanır.
- **Sanal makine koruması (Radon VM):** `radon.vm` içindeki sanal komut akışı okunur ve tip çıkarımıyla gerçek JVM bytecode'una geri çevrilir (try/catch, `new`, alan/metot erişimleri dahil); çevrilemeyen metot olduğu gibi bırakılır.
- **Koruma çözme:** şifreli metinler ve gizlenmiş sayılar, jar'ın kodu hiç çalıştırılmadan, korumalı bir bytecode emülatöründe (dosya/ağ/yansıma erişimi yok, adım sınırlı) geri açılır. Allatori, Bozar, ZKM, Branchlock ve DashO tarzı şifreleme, bozuk ZIP yapıları ve sahte `synthetic/bridge` bayrakları desteklenir.
- Jar-in-Jar / JarJar, multi-release sınıflar, Windows'ta yazılamayan dosya adları (CON, AUX, büyük/küçük harf çakışmaları) güvenle ele alınır.
- Çıktı Gradle düzeninde: `src/main/java`, `src/main/resources`, `nested/<jar>/…`, `DECOMPILE_REPORT.md`, isteğe bağlı `.zip`.
- Dahili kaynak gezgini (sözdizimi renklendirme, dosya arama `Ctrl+P`), geçmiş, ayarlar.
- Animasyonlu arayüz: sayfa geçişleri, kartların sırayla gelişi, bildirimler. **Ayarlar → Arayüz ve animasyon** bölümünden süre ayarlanır (Kapalı / Hızlı / Normal / Yavaş ya da 0–3x kaydırıcı) ve hareketli arka plan kapatılabilir.

## Kurulum

`dist/JarGlass-Setup-1.0.0.exe` dosyasını çalıştır. Java gerekmez (uygulamanın içinde gömülü).
Kurmadan denemek için: `dist/win-unpacked/JarGlass.exe`.

## Geliştirme

Gerekenler: JDK 17+ (jlink için JDK), Node.js 20+.

```bash
npm install
npm run dev        # motoru derler ve uygulamayı açar
npm run dist       # motor + gömülü JRE + Windows kurulum dosyası
```

Yapı:

- `engine/src` — Java motoru (analiz, eşleme, yeniden adlandırma, decompile, onarım, rapor)
- `engine/lib` — Vineflower 1.12, CFR, Procyon, ASM, Gson (fat jar'a gömülür)
- `engine/legacy` — Vineflower 1.10.1 (ayrı JVM'de onarım için)
- `electron/` — ana süreç + preload
- `renderer/` — arayüz (HTML/CSS/JS)
- `scripts/` — motor, JRE ve ikon üretim betikleri

Motor tek başına da kullanılabilir:

```bash
java -jar engine/build/engine.jar analyze mod.jar
```
