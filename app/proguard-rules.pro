# XMLBeans reads Java class names from the OOXML/XMLBeans .xsb schema resources.
# Keep those types and the constructors it looks up, not every POI/app method.
# Applies to the generated OOXML types and XMLBeans' own typed value classes.
-keep,allowoptimization interface ** extends org.apache.xmlbeans.XmlObject
-keep,allowoptimization class ** implements org.apache.xmlbeans.XmlObject {
    <init>(org.apache.xmlbeans.SchemaType);
    <init>(org.apache.xmlbeans.SchemaType, boolean);
}

# SchemaTypeSystemImpl loads TypeSystemHolder by name and reads typeSystem.
-keep,allowoptimization class org.apache.poi.schemas.ooxml.system.ooxml.TypeSystemHolder {
    public static org.apache.poi.schemas.ooxml.system.ooxml.TypeSystemHolder typeSystem;
}
-keep,allowoptimization class org.apache.xmlbeans.metadata.system.**.TypeSystemHolder {
    public static ** typeSystem;
}

# SchemaTypeImpl loads the generated $Enum class by name and reads its table.
-keep,allowoptimization class ** extends org.apache.xmlbeans.StringEnumAbstractBase {
    public static org.apache.xmlbeans.StringEnumAbstractBase$Table table;
}

# Do not exclude/rename org/apache/poi/schemas/**/*.xsb or
# org/apache/xmlbeans/metadata/**/*.xsb in Android packaging. R8's Android
# resource shrinker does not shrink these Java resources; verify them in the APK.
# POI 5.5.1 relation/record factories use constructor references, not a reason to
# keep all XWPF/HSLF classes. No desktop ImageRenderer service is used by the app.

# Missing compile-time annotations only (actual release missing_rules.txt).
-dontwarn aQute.bnd.annotation.baseline.BaselineIgnore
-dontwarn aQute.bnd.annotation.spi.ServiceConsumer
-dontwarn aQute.bnd.annotation.spi.ServiceProvider
-dontwarn edu.umd.cs.findbugs.annotations.Nullable
-dontwarn edu.umd.cs.findbugs.annotations.SuppressFBWarnings
-dontwarn org.jspecify.annotations.NullMarked

# Standard POI exposes desktop signatures even on its read-only models.
# DocxRenderer uses XWPF parsing + Android text/BitmapFactory; PPTX uses OPCPackage
# + XmlPullParser; legacy PPT reads HSLF text/images without AWT geometry/draw.
# These rules do NOT supply AWT or make POI's desktop drawing APIs Android-safe.
-dontwarn java.awt.Color
-dontwarn java.awt.Dimension
-dontwarn java.awt.Rectangle
-dontwarn java.awt.color.ColorSpace
-dontwarn java.awt.geom.AffineTransform
-dontwarn java.awt.geom.Dimension2D
-dontwarn java.awt.geom.Path2D
-dontwarn java.awt.geom.PathIterator
-dontwarn java.awt.geom.Point2D
-dontwarn java.awt.geom.Rectangle2D$Double
-dontwarn java.awt.geom.Rectangle2D
-dontwarn java.awt.image.BufferedImage
-dontwarn java.awt.image.ColorModel
-dontwarn java.awt.image.ComponentColorModel
-dontwarn java.awt.image.DirectColorModel
-dontwarn java.awt.image.IndexColorModel
-dontwarn java.awt.image.PackedColorModel
-dontwarn javax.imageio.ImageIO

# StAX overloads are unused: XWPF parses InputStream with XMLBeans' SAX loader;
# PPTX XML uses Android XmlPullParser. Do not extend suppression to SAX/DOM.
-dontwarn javax.xml.stream.Location
-dontwarn javax.xml.stream.XMLStreamException
-dontwarn javax.xml.stream.XMLStreamReader

# Optional Saxon XPath/XQuery backend. POI's DOCX simple selectPath expressions
# use XMLBeans' built-in XPath engine; arbitrary XPath 2/XQuery is not supported.
# Saxon is NOT an automatic safe fallback when a built-in expression fails.
-dontwarn net.sf.saxon.Configuration
-dontwarn net.sf.saxon.dom.DOMNodeWrapper
-dontwarn net.sf.saxon.om.Item
-dontwarn net.sf.saxon.om.NamespaceUri
-dontwarn net.sf.saxon.om.NodeInfo
-dontwarn net.sf.saxon.om.Sequence
-dontwarn net.sf.saxon.om.SequenceTool
-dontwarn net.sf.saxon.sxpath.IndependentContext
-dontwarn net.sf.saxon.sxpath.XPathDynamicContext
-dontwarn net.sf.saxon.sxpath.XPathEvaluator
-dontwarn net.sf.saxon.sxpath.XPathExpression
-dontwarn net.sf.saxon.sxpath.XPathStaticContext
-dontwarn net.sf.saxon.sxpath.XPathVariable
-dontwarn net.sf.saxon.tree.wrapper.VirtualNode
-dontwarn net.sf.saxon.value.DateTimeValue
-dontwarn net.sf.saxon.value.GDateValue

# Batik is only POI's desktop SVG renderer. Native images use BitmapFactory;
# SVG/WMF/EMF decoding is unsupported and currently skipped when it returns null.
# These rules do not add support or an explicit user-visible image fallback.
# Verify/document that limitation separately; never count a blank image as a pass.
-dontwarn org.apache.batik.anim.dom.SAXSVGDocumentFactory
-dontwarn org.apache.batik.bridge.BridgeContext
-dontwarn org.apache.batik.bridge.DocumentLoader
-dontwarn org.apache.batik.bridge.GVTBuilder
-dontwarn org.apache.batik.bridge.UserAgent
-dontwarn org.apache.batik.bridge.UserAgentAdapter
-dontwarn org.apache.batik.util.XMLResourceDescriptor

# Commons Compress optional Zstandard codec. The native Office path consumes
# bounded ZIP entries with java.util.zip first; Zstandard ZIP/other archive
# formats are not supported and must fail, not rely on this absent codec.
-dontwarn com.github.luben.zstd.ZstdInputStream

# log4j-api's optional OSGi discovery is unused on Android. Its bundled simple
# logger remains available; do not suppress missing log4j-api/core classes.
-dontwarn org.osgi.framework.Bundle
-dontwarn org.osgi.framework.BundleContext
-dontwarn org.osgi.framework.FrameworkUtil
-dontwarn org.osgi.framework.ServiceReference
-dontwarn org.osgi.framework.wiring.BundleRevision
