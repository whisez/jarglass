# Ölçüm

Motorun bugünkü hali ile değişiklikten sonraki halini aynı jar'larla, aynı ölçülerle karşılaştırır.

```bash
npm run bench          # hızlı set: 12 jar, bir koşu, yaklaşık 1 dakika
npm run bench:tam      # büyük jar'lar ve bench/yerel.json'daki yerel jar'lar da
npm run test:bench     # denetleyicinin kendi sınavı (motor çalışmaz)
```

Seçenekler doğrudan `node bench/run.mjs` ile verilir:

| Seçenek | Anlamı |
|---|---|
| `--yalniz duz,kotlin` | yalnız bu jar'lar |
| `--tekrar 3` | süre ve RAM için ortanca; koşular arası çıktı farkı da aranır |
| `--motor X.jar` | başka bir motor sürümünü ölç |
| `--adlandir` | "Karartılmış isimleri düzelt" seçeneği açıkken ölç |
| `--yeniden` | motoru çalıştırma, son çıktıları yeniden puanla |
| `--kaydet` | sonucu yeni taban (`bench/baseline.json`) yap |

Tabloda ok (`önce → şimdi`) yalnız gerçek değişiklikte çıkar; süre ve RAM'de ölçüm gürültüsü kadar fark gösterilmez.
Ayrıntı (hangi sınıf, hangi metot, hangi derleme hatası) `bench/work/rapor.md` dosyasındadır. Çözülen sınıf, hatalı metot,
yeniden derlenen ya da aynı davranış ölçülerinden biri tabandan kötüyse çıkış kodu 1 olur.

Gerekenler: `npm run engine` ile derlenmiş motor, `JAVA_HOME` ile gösterilen bir JDK 21+. RAM yalnız Windows'ta ölçülür.

## Set

| Ad | Ne | Asıl kaynağı |
|---|---|---|
| `duz` | Java 8: akış, istisna, generic, iç sınıf, enum, metin, dizi… | `fixtures/plain` |
| `modern` | Java 21: lambda, record, sealed, switch kalıpları, metin bloğu | `fixtures/modern` |
| `kotlin` | Kotlin 2.4: data, sealed, coroutine, inline, delegate, DSL | `fixtures/kotlin` |
| `fabric` | Fabric 1.21.1 modu, ara isimlerle, mixin, refmap, access widener, iç içe jar | `fixtures/fabric*` |
| `icice` | aynı Fabric modu, bütün kod iç içe jar'da (Fabric API böyle dağıtılır) | üretilir |
| `forge` | Forge 1.20.1 modu, SRG isimleriyle, access transformer, JarJar | `fixtures/forge*` |
| `adsiz` | `duz`, ProGuard tarzı: tek harfli adlar, hata ayıklama ve generic bilgisi yok | üretilir |
| `korumali` | `duz`, JarGlass korumasıyla: metin, sayı, akış, çağrı gizleme, VM | üretilir |
| `kasa` | `duz`, korumanın bütün katmanları ve şifreli kasa | üretilir |
| `bozuk` | sağlam sınıfların arasında 16 zor/bozuk girdi ve klasör dışına yazdırmaya çalışan adlar | `tools/Broken.java` |
| `kesik` | `duz`, %60'ında kesilmiş dosya | üretilir |
| `gson` | gerçek bir kitaplık | `engine/lib` |
| `jdcore`, `javaparser` | daha büyük gerçek kitaplıklar (`--tam`) | `engine/lib` |
| `buyuk` | motorun bütün kitaplıkları tek jar'da, 4.000'den fazla sınıf (`--tam`) | koşu sırasında birleşir |

Kendi jar'ını eklemek için `yerel.ornek.json` dosyasını `yerel.json` diye kopyala (kitaplık olarak klasör de verilebilir).
O dosya ve jar'lar git'e girmez.

Örneklerdeki Minecraft, Fabric ve Forge sınıfları oyundan alınmadı: `fixtures/stubs` içindeki, elle yazılmış, gövdesiz tanımlardır.

## Ölçüler

Puanı motor vermez. `tools/Check.java`, çıkan kaynakları javac ile okur ve özgün sınıflarla karşılaştırır.

- **Çözülen sınıf:** kaynağı var, sözdizimi doğru, içinde "çözülemedi" işareti yok ve bytecode'daki her metodu ve iç sınıfı kaynakta duruyor. İç içe sınıflar dış sınıfla birlikte tek sayılır.
- **Hatalı metot:** çözülemeyen, kaynakta hiç olmayan ya da içinde derleme hatası bulunan metot. Bir metot bir kez sayılır; sözdizimi bozuk dosyanın bütün metotları hatalıdır.
- **Yeniden derlenen:** kaynak dosya tek başına, özgün sınıflar ve kitaplıklarla birlikte javac'tan geçiyor. Kitaplığı elde olmadığı için sınanamayan sınıflar paydaya girmez, ayrıca yazılır.
- **Aynı davranış:** kendi test programlarımız çözülmeden önce ve yeniden derlendikten sonra çalıştırılır, yazdıkları satırlar karşılaştırılır. Derlenmeyen dosyanın yerine asıl sınıf konur; yani bu sayı "derlenen kod doğru mu" sorusunun cevabıdır. Kotlin'in `constructor-impl` gibi Java'da yazılamayan metot adları kaynakta mecburen değişir; böyle bir metodu olan sınıf da asıl haliyle çalıştırılır.
- **Deobf sonrası sınıflarla aynı davranış:** aynı program yalnız motorun temizlediği sınıflarla; deobf'un bir şeyi bozup bozmadığını gösterir.
- **Metin sabiti:** korumalı jar'larda, asıl programdaki metinlerin kaçı kaynakta geri geldi.
- **Süre:** motorun başlamasından kapanmasına kadar. **RAM:** motorun ve açtığı alt süreçlerin toplam çalışma kümesinin en yüksek hali (50 ms aralıkla).

Motor, uygulamanın kullandığı JVM ayarlarıyla (`electron/java-args.js`) ve varsayılan seçeneklerle çalışır. İki fark var:
bellek sınırı 4 GB'a sabitlenir (uygulama boş belleğe göre seçer) ve sınıf arşivi (CDS) kullanılmaz.

Süre ve RAM yalnız aynı bilgisayarda karşılaştırılabilir. Ortam tabandan farklıysa araç uyarır.

## Güvenlik

İncelenen jar'ların kodu çalıştırılmaz. Çalıştırılan tek şey, kaynağı bu klasörde duran test programlarıdır
(`duz`, `modern`, `kotlin` ve bunların `adsiz`, `korumali`, `kasa` halleri). Yerel jar'lar hiçbir zaman çalıştırılmaz.

## Örnek jar'ları yeniden üretmek

Gerekmez; jar'lar girdi sabit kalsın diye depoda durur. Örnek kaynaklar değişirse:

```bash
node bench/uret.mjs --kotlin <Gradle klasörü>/lib
```

JDK 21 ile üretildiler ve aynı kaynak aynı baytları verir. Korumalı iki jar her üretimde değişir; bu yüzden yalnız `--koru`
ile yenilenir ve o zaman taban da yeniden alınmalıdır. Kotlin derleyicisi depoda yok, bir Gradle dağıtımının içindeki kullanılır.

`bench/lib` içindeki `kotlin-stdlib-2.4.21.jar` ve `annotations-24.0.1.jar` (JetBrains, Apache License 2.0) yalnız Kotlin
çıktısını yeniden derlemek içindir; uygulamaya ve kurulum dosyasına girmez.
