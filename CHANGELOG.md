# Değişiklikler

## Yayımlanmamış

**Arayüz**
- Yıldız efekti kaldırıldı, yerine blok vadisi üstünde duran cam küplü 3B arka plan geldi; iş ilerledikçe bloklar yanıyor. Yan menü yazıları her zaman görünür.
- Çalışma ekranı, Kod Gezgini (sekmeler, tanıma git, arama, yan yana görünüm) ve sürüm karşılaştırma eklendi.

- Uygulama tek pencere açıyor, görev çubuğunda kendi simgesi görünüyor.
- Kod Gezgini'nde elle yeniden adlandırma (F2) ve mod bilgisi, Ayarlar'da deobfuscation adımları ve Java belleği eklendi.

**Güvenlik**
- İncelenen jar'ın kodu artık hiçbir adımda çalıştırılmıyor; metin ve sayı çözme izole yorumlayıcıda yapılıyor.

**Motor**
- Bozuk ZIP başlığı, yarım kalmış jar, tekrarlı ya da çok uzun ad, Windows'ta yasak ad ve klasör dışına çıkan girdiler işi durdurmuyor. Bir sınıf bozuksa diğerleri çıkarılmaya devam ediyor.
- Çıkan kaynak Java derleyicisinden geçiriliyor ve asıl bytecode ile karşılaştırılıyor; yanlış ya da derlenmeyen metot diğer decompiler'lardan alınıyor.
- Yalnız iç içe jar'larında kod bulunan modların isimleri de çevriliyor.
- Gizlenmiş `invokedynamic` çağrıları ve sayı havuzları çözülüyor. Her deobfuscation adımı doğrulanıyor, bozan adım geri alınıyor. Açılamayan şifreli kasa artık başarı gibi gösterilmiyor.
- Gradle projesi, `rapor.html` ve `rapor.json` üretiliyor.

- Enum gövdeleri ve sabit adları geri konuyor; mixin, access widener ve refmap içindeki adlar da çevriliyor.
- Takılan sınıf durduruluyor, bellek yetmezse iş bir kez yeniden deneniyor.
- Yeni denetimler yüzünden çıkarma eskisinden yavaş; büyük jar'da yaklaşık iki kat.

**Geliştirme**
- `npm run bench`: tekrar üretilebilir kalite, süre ve RAM ölçümü.
