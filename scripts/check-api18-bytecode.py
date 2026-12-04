"""Check compiled classes for platform references that do not exist in the real Android 18 bootclasspath.

The app has no core-library desugaring, so a reference to e.g. AtomicLong.accumulateAndGet or any
java.util.function type links against API 18 at run time and fails there (NoSuchMethodError /
NoClassDefFoundError), even though host unit tests on a modern JDK pass.

Every Class / Methodref / InterfaceMethodref / Fieldref in the constant pool of the given classes whose owner
lives in a platform package (java/, javax/, android/, dalvik/, org/json/, org/xml/, org/w3c/, org/apache/) is
resolved against platforms/android-18/android.jar (superclasses and interfaces included). Unresolved
references are reported and the exit status is 1.

    python3 scripts/check-api18-bytecode.py --android-jar $ANDROID_HOME/platforms/android-18/android.jar \
        --classes <dir-or-class> [<dir-or-class> ...] [--report out.json]

Lambdas compiled by Kotlin/javac to invokedynamic are desugared by D8 (min-api 18); their
LambdaMetafactory bootstrap references are therefore not counted, but any java.util.function TYPE a lambda
implements still appears as a Class/InterfaceMethodref and is checked.
"""
import argparse
import json
import os
import re
import subprocess
import sys

PLATFORM = ("java/", "javax/", "android/", "dalvik/", "org/json/", "org/xml/", "org/w3c/", "org/apache/")
# invokedynamic bootstraps that D8 rewrites (lambda/string-concat desugaring); not runtime references.
DESUGARED = {
    ("java/lang/invoke/LambdaMetafactory", "metafactory"),
    ("java/lang/invoke/LambdaMetafactory", "altMetafactory"),
    ("java/lang/invoke/StringConcatFactory", "makeConcatWithConstants"),
}
REF = re.compile(r"=\s+(Methodref|InterfaceMethodref|Fieldref|Class)\s+\S+\s+//\s+(.+)$")


def javap(args):
    return subprocess.run(["javap"] + args, check=False, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          encoding="utf-8", errors="replace").stdout


def class_files(paths):
    for path in paths:
        if os.path.isfile(path) and path.endswith(".class"):
            yield path
        for root, _, names in os.walk(path):
            for name in names:
                if name.endswith(".class"):
                    yield os.path.join(root, name)


def references(class_file):
    found = set()
    for line in javap(["-v", "-p", class_file]).splitlines():
        match = REF.search(line)
        if not match:
            continue
        kind, text = match.groups()
        text = text.strip()
        if kind == "Class":
            name = text.strip('"')
            while name.startswith("["):
                name = name[1:]
            if name.startswith("L") and name.endswith(";"):
                name = name[1:-1]
            found.add(("class", name, None, None))
            continue
        owner, _, member = text.partition(".")
        name, _, descriptor = member.partition(":")
        found.add((kind, owner.strip('"'), name.strip('"'), descriptor))
    return found


class Platform:
    """Members of android.jar classes, read from the EXTRACTED class files by path - never through a classpath,
    because javap/javac would silently prefer the host JDK's own java.* classes."""

    def __init__(self, jar):
        import tempfile, zipfile
        self.jar = jar
        self.root = tempfile.mkdtemp(prefix="android-api-")
        with zipfile.ZipFile(jar) as archive:
            archive.extractall(self.root, [n for n in archive.namelist() if n.endswith(".class")])
        self.cache = {}

    def describe(self, owner):
        if owner in self.cache:
            return self.cache[owner]
        path = os.path.join(self.root, owner + ".class")
        if not os.path.isfile(path):
            self.cache[owner] = None
            return None
        text = javap(["-p", "-s", path])
        members, supers = set(), []
        lines = text.splitlines()
        for index, line in enumerate(lines):
            stripped = line.strip()
            header = re.match(r".*?\b(class|interface)\s+(\S+?)(?:<.*?>)?(\s+extends\s+(.+?))?(\s+implements\s+(.+?))?\s*\{$", stripped)
            if header and index < 3:
                for group in (header.group(4), header.group(6)):
                    if group:
                        for part in re.split(r",\s*(?![^<]*>)", group):
                            supers.append(re.sub(r"<.*>", "", part).strip().replace(".", "/"))
                continue
            if stripped.startswith("descriptor:") and index > 0:
                descriptor = stripped.split(":", 1)[1].strip()
                declaration = lines[index - 1].strip().rstrip(";")
                if "(" in declaration:
                    before = declaration.split("(", 1)[0].split()
                    name = before[-1] if before else ""
                    if name.replace(".", "/") == owner or name == owner.split("/")[-1]:
                        name = "<init>"
                else:
                    name = declaration.split()[-1] if declaration.split() else ""
                members.add((name, descriptor))
        if owner == "java/lang/Object":
            members.add(("<init>", "()V"))
        info = (members, supers)
        self.cache[owner] = info
        return info

    def resolves(self, owner, name, descriptor, seen=None):
        seen = seen or set()
        if owner in seen:
            return False
        seen.add(owner)
        info = self.describe(owner)
        if info is None:
            return False
        members, supers = info
        if (name, descriptor) in members:
            return True
        # field references carry only the type; javap -s prints the same descriptor
        for parent in supers + (["java/lang/Object"] if owner != "java/lang/Object" else []):
            if self.resolves(parent, name, descriptor, seen):
                return True
        return False


DEX_MEMBER = re.compile(r"(L[^;\s]+;)\.([^:\s]+):(\S+)\s+//\s+(method|field)@")
DEX_TYPE = re.compile(r"(?:const-class|new-instance|check-cast|instance-of|new-array|filled-new-array)\b.*?,\s+\[*(L[^;\s]+;)\s+//\s+type@")
DEX_SUPER = re.compile(r"(?:Superclass|#\d+)\s+:\s+'\[*(L[^;']+;)'")


CLASS_DESCRIPTOR = re.compile(r"Class descriptor\s+:\s+'(L[^']+;)'")


def dex_references(dex_file, dexdump, prefixes=()):
    """Every method/field/type a DEX actually references (after D8 desugaring/backporting), optionally only
    inside classes whose descriptor starts with one of [prefixes] (e.g. Lcom/shilapi/xcertplay/forensics/)."""
    text = subprocess.run([dexdump, "-d", dex_file], check=True, stdout=subprocess.PIPE, encoding="utf-8", errors="replace").stdout
    found = set()
    current = ""
    for line in text.splitlines():
        match = CLASS_DESCRIPTOR.search(line)
        if match:
            current = match.group(1)
        if prefixes and not current.startswith(tuple(prefixes)):
            continue
        for owner, name, descriptor, kind in DEX_MEMBER.findall(line):
            found.add(("Methodref" if kind == "method" else "Fieldref", owner[1:-1], name, descriptor))
        for owner in DEX_TYPE.findall(line) + DEX_SUPER.findall(line):
            found.add(("class", owner[1:-1], None, None))
    return found


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--android-jar", required=True)
    parser.add_argument("--classes", nargs="*", default=[], help="class files/dirs (pre-D8: also lists what D8 would rewrite)")
    parser.add_argument("--dex", nargs="*", default=[], help="DEX files (exact: what runs on the device after D8)")
    parser.add_argument("--dexdump", default=None)
    parser.add_argument("--class-prefix", nargs="*", default=[],
                        help="only classes whose DEX descriptor starts with these (e.g. Lcom/shilapi/xcertplay/forensics/)")
    parser.add_argument("--report")
    arguments = parser.parse_args(argv)
    platform = Platform(arguments.android_jar)
    missing, checked, classes = [], 0, 0
    inputs = [(f, references(f)) for f in sorted(set(class_files(arguments.classes)))]
    inputs += [(f, dex_references(f, arguments.dexdump, arguments.class_prefix)) for f in arguments.dex]
    for class_file, found in inputs:
        classes += 1
        for kind, owner, name, descriptor in sorted(found, key=str):
            if not owner.startswith(PLATFORM) or (owner, name) in DESUGARED:
                continue
            checked += 1
            if kind == "class":
                ok = platform.describe(owner) is not None
            else:
                ok = platform.describe(owner) is not None and platform.resolves(owner, name, descriptor)
            if not ok:
                missing.append({"class": os.path.relpath(class_file), "kind": kind, "owner": owner, "name": name, "descriptor": descriptor})
    report = {"android_jar": arguments.android_jar, "classes": classes, "platform_references_checked": checked,
              "missing": missing, "pass": not missing}
    text = json.dumps(report, indent=2)
    if arguments.report:
        with open(arguments.report, "w", encoding="utf-8") as output:
            output.write(text + "\n")
    print(json.dumps({k: v for k, v in report.items() if k != "missing"}))
    for entry in missing:
        print("MISSING", entry["kind"], f'{entry["owner"]}.{entry["name"] or ""}{entry["descriptor"] or ""}', "in", entry["class"])
    return 0 if report["pass"] else 1


if __name__ == "__main__":
    sys.exit(main())
