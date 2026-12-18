"""Turn a decoded (apktool) AndroidManifest.xml into an Android Auto parked app.

Removes the com.google.android.gms.car.application meta-data, adds android:appCategory="video" to <application> and, on every activity (or alias) that has a
MAIN + LAUNCHER filter, a second MAIN + CAR_LAUNCHER filter. Same setup as the Parked Video test
app that Android Auto listed on the truck.

Usage: python3 patch_manifest.py path/to/AndroidManifest.xml
"""
import sys
import xml.etree.ElementTree as ET

A = "http://schemas.android.com/apk/res/android"
ET.register_namespace("android", A)


def q(name):
    return "{%s}%s" % (A, name)


def main(path):
    tree = ET.parse(path)
    root = tree.getroot()
    # Keep any other namespaces apktool wrote.
    app = root.find("application")
    app.set(q("appCategory"), "video")

    patched = []
    for tag in ("activity", "activity-alias"):
        for act in app.findall(tag):
            is_launcher = False
            has_car = False
            for f in act.findall("intent-filter"):
                actions = {a.get(q("name")) for a in f.findall("action")}
                cats = {c.get(q("name")) for c in f.findall("category")}
                if "android.intent.action.MAIN" in actions and "android.intent.category.LAUNCHER" in cats:
                    is_launcher = True
                if "android.intent.category.CAR_LAUNCHER" in cats:
                    has_car = True
            if is_launcher and not has_car:
                f = ET.SubElement(act, "intent-filter")
                ET.SubElement(f, "action", {q("name"): "android.intent.action.MAIN"})
                ET.SubElement(f, "category", {q("name"): "android.intent.category.CAR_LAUNCHER"})
                patched.append(act.get(q("name")))

    # Drop the "this is an Android Auto car app" declaration (VLC's audio-only car entry). Parked
    # Video had none, and both apps that kept one (VLC, Nuvio) weren't listed as parked apps.
    removed = []
    for md in list(app.findall("meta-data")):
        if md.get(q("name")) == "com.google.android.gms.car.application":
            app.remove(md)
            removed.append(md.get(q("resource")))
    print("removed car meta-data:", removed or "none")

    if not patched:
        sys.exit("no MAIN/LAUNCHER activity found")
    tree.write(path, encoding="utf-8", xml_declaration=True)
    print("appCategory=video; CAR_LAUNCHER added to:", ", ".join(patched))


if __name__ == "__main__":
    main(sys.argv[1])
