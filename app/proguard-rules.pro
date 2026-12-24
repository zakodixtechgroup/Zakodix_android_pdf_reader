# Custom view is inflated from XML by name.
-keep class tech.zakodix.pdfreader.PdfView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
