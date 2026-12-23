package com.ikram.apkbuild.build;

import com.ikram.apkbuild.Util;

import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Generate ViewBinding source (.java) dari layout XML proyek user, cara CodeAssist
 * (sintesis, TANPA unduh library androidx.viewbinding).
 *
 * Untuk tiap res/layout/*.xml -> class <Name>Binding di package <ns>.databinding
 * yang implements androidx.viewbinding.ViewBinding (interface kecil yang kita
 * embed sebagai aset/source). Hasil berupa file .java, di-compile ECJ sbg source
 * biasa. Menangani: field per android:id, <include> -> nested Binding.bind().
 */
public class ViewBindingGen {
    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
    private static final String PACKAGE_SUFFIX = "databinding";

    private final Util.Log log;

    public ViewBindingGen(Util.Log log) { this.log = log; }

    /** Generate binding utk semua layout di layoutDir -> tulis ke outDir. Return jumlah file. */
    public int generate(File layoutDir, File outDir, String namespace) {
        if (!layoutDir.isDirectory()) return 0;
        File[] files = layoutDir.listFiles();
        if (files == null) return 0;
        int n = 0;
        for (File f : files) {
            if (f.getName().endsWith(".xml")) {
                try {
                    Binding b = parse(f);
                    if (b != null) {
                        String java = render(b, namespace);
                        File out = new File(outDir, (namespace + "." + PACKAGE_SUFFIX).replace('.', '/') + "/" + b.simpleName + ".java");
                        // Tulis hanya bila berubah: mtime yang selalu baru membuat genHash
                        // berubah tiap stage resource jalan -> fingerprint stage lain
                        // ikut gugur dan cache tak pernah stabil.
                        if (!java.equals(Util.readText(out))) Util.writeText(out, java);
                        n++;
                    }
                } catch (Exception e) {
                    log.problem("[vb] gagal parse " + f.getName() + ": " + e.getMessage());
                }
            }
        }
        if (n > 0) log.log("[vb] generate " + n + " binding");
        return n;
    }


    private Binding parse(File f) throws Exception {
        Binding b = new Binding();
        b.layoutName = f.getName().replace(".xml", "");
        b.simpleName = toBindingName(b.layoutName);
        // gunakan android.util.Xml agar android.jar tersedia
        XmlPullParser p;
        try (FileInputStream in = new FileInputStream(f)) {
            p = Xml.newPullParser();
            p.setInput(in, "UTF-8");
            int ev = p.getEventType();
            boolean rootDone = false;
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG) {
                    String tag = p.getName();
                    String id = p.getAttributeValue(ANDROID_NS, "id");
                    String type = fqViewType(tag);
                    String viewType = type;
                    boolean isInclude = false;
                    if (tag.equals("include")) {
                        isInclude = true;
                        // viewType dari include layout (pakai R type via bind)
                        String layoutRef = p.getAttributeValue(null, "layout");
                        if (layoutRef != null) {
                            String nm = layoutRef.substring(layoutRef.lastIndexOf('/') + 1);
                            String includeCls = toBindingName(nm);
                            viewType = includeCls; // bound via .bind()
                            // <include> tanpa android:id TIDAK punya field binding
                            // (sama seperti ViewBinding asli). Mengarang id dari nama
                            // layout menghasilkan R.id.<nama_layout> yang tidak ada
                            // -> "layout_x cannot be resolved" saat compileJava.
                        }
                    }
                    if (id != null && id.startsWith("@+id/")) {
                        String resId = id.substring("@+id/".length());
                        String fieldName = camel(resId);
                        b.fields.add(new Field(fieldName, viewType, resId, isInclude));
                    }
                    if (!rootDone) {
                        b.rootType = viewType;
                        rootDone = true;
                    }
                }
                ev = p.next();
            }
        }
        if (b.rootType == null) return null;
        return b;
    }

    /** Map tag XML -> tipe View FQN. */
    private String fqViewType(String tag) {
        // Tag FQN (mis. com.nx.music.SpectrumView, com.google.android.material.card.MaterialCardView,
        // androidx.appcompat.widget.AppCompatTextView) SUDAH berupa tipe: pakai apa adanya.
        // Tanpa ini tag custom jatuh ke fallback "android.view.View" -> field binding bertipe View
        // sementara kode user butuh tipe asli -> "incompatible types". Ini penyebab binding gagal
        // pada layout yang memakai view custom.
        if (tag.indexOf('.') >= 0) return tag;
        switch (tag) {
            case "View": return "android.view.View";
            case "ViewGroup": return "android.view.ViewGroup";
            case "TextView": return "android.widget.TextView";
            case "EditText": return "android.widget.EditText";
            case "Button": return "android.widget.Button";
            case "ImageButton": return "android.widget.ImageButton";
            case "ImageView": return "android.widget.ImageView";
            case "CheckBox": return "android.widget.CheckBox";
            case "RadioButton": return "android.widget.RadioButton";
            case "RadioGroup": return "android.widget.RadioGroup";
            case "Switch": return "android.widget.Switch";
            case "SeekBar": return "android.widget.SeekBar";
            case "ProgressBar": return "android.widget.ProgressBar";
            case "Spinner": return "android.widget.Spinner";
            case "LinearLayout": return "android.widget.LinearLayout";
            case "RelativeLayout": return "android.widget.RelativeLayout";
            case "FrameLayout": return "android.widget.FrameLayout";
            case "GridLayout": return "android.widget.GridLayout";
            case "TableLayout": return "android.widget.TableLayout";
            case "TableRow": return "android.widget.TableRow";
            case "ScrollView": return "android.widget.ScrollView";
            case "HorizontalScrollView": return "android.widget.HorizontalScrollView";
            case "ListView": return "android.widget.ListView";
            case "GridView": return "android.widget.GridView";
            case "Space": return "android.widget.Space";
            case "RecyclerView": return "androidx.recyclerview.widget.RecyclerView";
            default: return "android.view.View";
        }
    }

    private String render(Binding b, String ns) {
        String r = ns == null || ns.isEmpty() ? "R" : ns + ".R";
        String pkg = ns + "." + PACKAGE_SUFFIX;
        StringBuilder sb = new StringBuilder();
        sb.append("package ").append(pkg).append(";\n\n");
        sb.append("public final class ").append(b.simpleName).append(" implements androidx.viewbinding.ViewBinding {\n");
        sb.append("  private final ").append(b.rootType).append(" rootView;\n");
        for (Field fl : b.fields) sb.append("  public final ").append(fl.viewType).append(' ').append(fl.name).append(";\n");
        sb.append('\n');
        // constructor
        sb.append("  private ").append(b.simpleName).append("(");
        sb.append(b.rootType).append(" rootView");
        for (Field fl : b.fields) sb.append(", ").append(fl.viewType).append(' ').append(fl.name);
        sb.append(") {\n    this.rootView = rootView;\n");
        for (Field fl : b.fields) sb.append("    this.").append(fl.name).append(" = ").append(fl.name).append(";\n");
        sb.append("  }\n\n");
        // getRoot
        sb.append("  @java.lang.Override\n  public ").append(b.rootType).append(" getRoot() { return rootView; }\n\n");
        // inflate overloads
        sb.append("  public static ").append(b.simpleName).append(" inflate(android.view.LayoutInflater inflater) {\n")
          .append("    return inflate(inflater, null, false);\n  }\n\n");
        sb.append("  public static ").append(b.simpleName)
          .append(" inflate(android.view.LayoutInflater inflater, android.view.ViewGroup parent, boolean attach) {\n")
          .append("    android.view.View root = inflater.inflate(").append(r).append(".layout.").append(b.layoutName).append(", parent, false);\n")
          .append("    if (attach) parent.addView(root);\n")
          .append("    return bind(root);\n  }\n\n");
        // bind
        sb.append("  public static ").append(b.simpleName).append(" bind(android.view.View rootView) {\n");
        for (Field fl : b.fields) {
            String idRef = r + ".id." + fl.resId;
            if (fl.include) {
                String vv = fl.name + "View";
                sb.append("    android.view.View ").append(vv).append(" = rootView.findViewById(").append(idRef).append(");\n");
                sb.append("    if (").append(vv).append(" == null) throw new java.lang.NullPointerException(\"Missing view: ").append(fl.resId).append("\");\n");
                sb.append("    ").append(fl.viewType).append(' ').append(fl.name).append(" = ").append(fl.viewType).append(".bind(").append(vv).append(");\n");
            } else {
                sb.append("    ").append(fl.viewType).append(' ').append(fl.name).append(" = rootView.findViewById(").append(idRef).append(");\n");
                sb.append("    if (").append(fl.name).append(" == null) throw new java.lang.NullPointerException(\"Missing view: ").append(fl.resId).append("\");\n");
            }
        }
        StringBuilder args = new StringBuilder("((").append(b.rootType).append(") rootView");
        for (Field fl : b.fields) args.append(", ").append(fl.name);
        sb.append("    return new ").append(b.simpleName).append(args).append(");\n");
        sb.append("  }\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String toBindingName(String layout) {
        // activity_main -> ActivityMainBinding ; fragment_foo -> FragmentFooBinding
        StringBuilder sb = new StringBuilder();
        boolean up = true;
        for (char c : layout.toCharArray()) {
            if (c == '_') { up = true; }
            else if (up) { sb.append(Character.toUpperCase(c)); up = false; }
            else sb.append(c);
        }
        return sb.toString() + "Binding";
    }
    private static String camel(String s) {
        StringBuilder sb = new StringBuilder();
        boolean up = false;
        for (char c : s.toCharArray()) {
            if (c == '_') up = true;
            else if (up) { sb.append(Character.toUpperCase(c)); up = false; }
            else sb.append(c);
        }
        return sb.toString();
    }
}

/** Top-level (bukan nest mate) agar D8 tak error nest-mate. */
final class Field {
    String name; String viewType; String resId; boolean include;
    Field(String name, String viewType, String resId, boolean include) {
        this.name = name; this.viewType = viewType; this.resId = resId; this.include = include;
    }
}

/** Top-level model binding. */
final class Binding {
    String layoutName; String simpleName; String rootType; java.util.List<Field> fields = new java.util.ArrayList<>();
}
