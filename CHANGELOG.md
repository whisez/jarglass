# Değişiklikler

## Yayımlanmamış

**Arayüz**
- Yıldız efekti kaldırıldı, yerine 3B cam arka plan geldi. Yan menü yazıları her zaman görünür.
- Çalışma ekranı, Kod Gezgini (sekmeler, tanıma git, arama, yan yana görünüm) ve sürüm karşılaştırma eklendi.

**Güvenlik**
- İncelenen jar'ın kodu artık hiçbir adımda çalıştırılmıyor; metin ve sayı çözme izole yorumlayıcıda yapılıyor.

**Motor**
- Bozuk ZIP başlığı, yarım kalmış jar, tekrarlı ya da çok uzun ad, Windows'ta yasak ad ve klasör dışına çıkan girdiler işi durdurmuyor. Bir sınıf bozuksa diğerleri çıkarılmaya devam ediyor.
- Çıkan kaynak Java derleyicisinden geçiriliyor ve asıl bytecode ile karşılaştırılıyor; yanlış ya da derlenmeyen metot diğer decompiler'lardan alınıyor.
- Yalnız iç içe jar'larında kod bulunan modların isimleri de çevriliyor.
- Gizlenmiş `invokedynamic` çağrıları ve sayı havuzları çözülüyor. Her deobfuscation adımı doğrulanıyor, bozan adım geri alınıyor. Açılamayan şifreli kasa artık başarı gibi gösterilmiyor.
- Gradle projesi, `rapor.html` ve `rapor.json` üretiliyor.

**Geliştirme**
- `npm run bench`: tekrar üretilebilir kalite, süre ve RAM ölçümü.
