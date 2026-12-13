package wtf.x.xposed.telegram_disable_stories;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

final class TelegramUiLocator {
    private static final Charset UTF_8 = Charset.forName("UTF-8");
    static final String USER_CLASS = "org.telegram.tgnet.TLRPC$User";
    static final String NEWS = "news_feed";
    static final String POSTING = "storiesPosting";
    static final String ENTITIES = "stories_entities";

    private final ArrayList<StoryTarget> stories = new ArrayList<>();
    private final Map<String, String> buttons = new HashMap<>();
    private final Map<String, String> configFields = new HashMap<>();
    private final ArrayList<Check> checks = new ArrayList<>();

    static final class StoryTarget {
        final String className;
        final String methodName;
        final String controllerName;
        final Set<String> controllerChecks;

        StoryTarget(String className, String methodName, String controllerName, Set<String> controllerChecks) {
            this.className = className;
            this.methodName = methodName;
            this.controllerName = controllerName;
            this.controllerChecks = controllerChecks;
        }
    }

    static final class Check {
        final String className;
        final String methodName;
        final boolean takesUser;
        final Set<String> fields = new LinkedHashSet<>();

        Check(String className, String methodName, boolean takesUser) {
            this.className = className;
            this.methodName = methodName;
            this.takesUser = takesUser;
        }
    }

    StoryTarget storyTarget() {
        return stories.size() == 1 ? stories.get(0) : null;
    }

    String storyButton(String className) {
        return buttons.get(className);
    }

    // Config declarations and their readers can live in different DEX files.
    Check findCheck(String key, boolean takesUser) {
        String field = configFields.get(key);
        if (field == null) {
            return null;
        }

        Check match = null;
        for (Check check : checks) {
            if (check.takesUser == takesUser && check.fields.contains(field)) {
                if (match != null) {
                    return null;
                }
                match = check;
            }
        }
        return match;
    }

    static TelegramUiLocator find(String[] apkPaths) throws IOException {
        TelegramUiLocator targets = new TelegramUiLocator();
        for (String path : apkPaths) {
            try (ZipFile apk = new ZipFile(path)) {
                Enumeration<? extends ZipEntry> entries = apk.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (!entry.getName().matches("classes[0-9]*\\.dex")) {
                        continue;
                    }
                    long size = entry.getSize();
                    if (size < 0 || size > Integer.MAX_VALUE) {
                        throw new IOException("Invalid DEX size: " + size);
                    }
                    try (DataInputStream input = new DataInputStream(apk.getInputStream(entry))) {
                        byte[] bytes = new byte[(int) size];
                        input.readFully(bytes);
                        new Dex(bytes).findTargets(targets);
                    }
                }
            }
        }
        return targets;
    }

    // Only indexes and instruction references are needed; no decompilation or name mapping.
    private static final class Dex {
        private final ByteBuffer data;
        private final byte[] bytes;
        private final String[] strings;
        private final int stringIds;
        private final int typeIds;
        private final int protoIds;
        private final int fieldIds;
        private final int methodIds;

        Dex(byte[] bytes) throws IOException {
            this.bytes = bytes;
            data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            if (bytes.length < 112 || data.getInt(0) != 0x0a786564
                    || data.getInt(36) != 112 || data.getInt(40) != 0x12345678) {
                throw new IOException("Unsupported DEX header");
            }
            strings = new String[data.getInt(56)];
            stringIds = data.getInt(60);
            typeIds = data.getInt(68);
            protoIds = data.getInt(76);
            fieldIds = data.getInt(84);
            methodIds = data.getInt(92);
        }

        void findTargets(TelegramUiLocator targets) throws IOException {
            int classCount = data.getInt(96);
            int classDefs = data.getInt(100);
            for (int index = 0; index < classCount; index++) {
                int classData = data.getInt(classDefs + index * 32 + 24);
                if (classData == 0) {
                    continue;
                }
                ByteBuffer cursor = data.duplicate().order(ByteOrder.LITTLE_ENDIAN);
                cursor.position(classData);
                int staticFields = readUleb128(cursor);
                int instanceFields = readUleb128(cursor);
                int directMethods = readUleb128(cursor);
                int virtualMethods = readUleb128(cursor);
                for (int field = 0; field < staticFields + instanceFields; field++) {
                    readUleb128(cursor);
                    readUleb128(cursor);
                }
                readMethods(cursor, directMethods, targets);
                readMethods(cursor, virtualMethods, targets);
            }
        }

        private void readMethods(ByteBuffer cursor, int count, TelegramUiLocator targets) throws IOException {
            int methodIndex = 0;
            for (int index = 0; index < count; index++) {
                methodIndex += readUleb128(cursor);
                int access = readUleb128(cursor);
                int code = readUleb128(cursor);
                if (code == 0 || (access & 0x8) != 0) {
                    continue;
                }
                switch (shorty(methodIndex)) {
                    case "VI":
                        if ((access & 0x10000) != 0) {
                            inspectConfig(methodIndex, code, targets);
                        }
                        break;
                    case "Z":
                        inspectCheck(methodIndex, code, false, targets);
                        break;
                    case "ZL":
                        int proto = unsignedShort(methodIds + methodIndex * 8 + 2);
                        int parameters = data.getInt(protoIds + proto * 12 + 8);
                        if (type(unsignedShort(parameters + 4)).equals("Lorg/telegram/tgnet/TLRPC$User;")) {
                            inspectCheck(methodIndex, code, true, targets);
                        }
                        break;
                    case "VZ":
                        inspectVisibility(methodIndex, code, targets);
                        break;
                    case "LL":
                        if (methodName(methodIndex).equals("createView")) {
                            inspectButton(methodIndex, code, targets);
                        }
                        break;
                }
            }
        }

        private void inspectConfig(int method, int code, TelegramUiLocator targets) throws IOException {
            String owner = methodOwner(method);
            String key = null;
            int end = codeEnd(code);
            for (int p = code + 16; p < end; p = next(p, end)) {
                int opcode = bytes[p] & 0xff;
                if (opcode == 0x1a || opcode == 0x1b) {
                    String value = literal(p);
                    if (NEWS.equals(value) || POSTING.equals(value) || ENTITIES.equals(value)) {
                        key = value;
                    }
                } else if (key != null && opcode == 0x5b) { // iput-object
                    // Ignore writes to the builder; only the constructor's own field holds the setting.
                    int field = fieldIds + unsignedShort(p + 2) * 8;
                    if (type(unsignedShort(field)).equals(owner)) {
                        String name = fieldName(field);
                        if (targets.configFields.containsKey(key) && !name.equals(targets.configFields.get(key))) {
                            targets.configFields.put(key, null);
                        } else {
                            targets.configFields.put(key, name);
                        }
                        key = null;
                    }
                }
            }
        }

        private void inspectCheck(int method, int code, boolean takesUser, TelegramUiLocator targets) throws IOException {
            boolean enabled = false;
            boolean premium = false;
            boolean disabled = false;
            int end = codeEnd(code);
            for (int p = code + 16; p < end; p = next(p, end)) {
                int opcode = bytes[p] & 0xff;
                if (opcode == 0x1a || opcode == 0x1b) {
                    switch (literal(p)) {
                        case "enabled":
                            enabled = true;
                            break;
                        case "premium":
                            premium = true;
                            break;
                        case "disabled":
                            disabled = true;
                            break;
                    }
                }
            }
            if (!enabled || !premium || !disabled) {
                return;
            }

            Check check = new Check(className(methodOwner(method)), methodName(method), takesUser);
            for (int p = code + 16; p < end; p = next(p, end)) {
                if (bytes[p] == 0x54) {
                    check.fields.add(fieldName(fieldIds + unsignedShort(p + 2) * 8));
                }
            }
            targets.checks.add(check);
        }

        private void inspectVisibility(int method, int code, TelegramUiLocator targets) throws IOException {
            String controller = null;
            Set<Integer> lists = new LinkedHashSet<>();
            int animations = 0;
            int end = codeEnd(code);
            for (int p = code + 16; p < end; p = next(p, end)) {
                int opcode = bytes[p] & 0xff;
                if (opcode == 0x54) { // iget-object
                    int field = fieldIds + unsignedShort(p + 2) * 8;
                    if (!type(unsignedShort(field + 2)).equals("Ljava/util/ArrayList;")) {
                        continue;
                    }
                    String owner = type(unsignedShort(field));
                    if (controller != null && !controller.equals(owner)) {
                        return;
                    }
                    controller = owner;
                    lists.add(field);
                } else if (opcode == 0x71 || opcode == 0x77) {
                    int called = unsignedShort(p + 2);
                    if (methodOwner(called).equals("Landroid/animation/ValueAnimator;") && methodName(called).equals("ofFloat")) {
                        animations++;
                    }
                }
            }
            if (lists.size() != 2 || animations < 2) {
                return;
            }

            // updateStoriesVisibility calls hasOnlySelfStories before reading either feed list.
            Set<String> checks = new LinkedHashSet<>();
            for (int p = code + 16; p < end; p = next(p, end)) {
                if (bytes[p] == 0x6e || bytes[p] == 0x74) {
                    int called = unsignedShort(p + 2);
                    if (methodOwner(called).equals(controller) && shorty(called).equals("Z")) {
                        checks.add(methodName(called));
                    }
                }
            }
            if (checks.size() == 2) {
                targets.stories.add(new StoryTarget(className(methodOwner(method)), methodName(method),
                        className(controller), checks));
            }
        }

        private void inspectButton(int method, int code, TelegramUiLocator targets) throws IOException {
            String owner = methodOwner(method);
            int lastField = -1;
            int fieldRegister = -1;
            String button = null;
            int end = codeEnd(code);
            for (int p = code + 16; p < end; p = next(p, end)) {
                int opcode = bytes[p] & 0xff;
                if (opcode == 0x54) {
                    lastField = fieldIds + unsignedShort(p + 2) * 8;
                    fieldRegister = bytes[p + 1] & 0xf;
                } else if (lastField != -1 && (opcode == 0x6e || opcode == 0x74)) {
                    int called = unsignedShort(p + 2);
                    int receiver = opcode == 0x6e ? unsignedShort(p + 4) & 0xf : unsignedShort(p + 4);
                    if (receiver == fieldRegister && methodName(called).equals("setImageResource")
                            && type(unsignedShort(lastField)).equals(owner)
                            && type(unsignedShort(lastField + 2)).equals(methodOwner(called))) {
                        if (button != null) {
                            return;
                        }
                        button = string(data.getInt(lastField + 4));
                    }
                    lastField = -1;
                } else if (button != null && (opcode == 0x1a || opcode == 0x1b) && literal(p).equals("storyhint")) {
                    // Only the Story FAB gets its icon in createView, just before the hint.
                    targets.buttons.put(className(owner), button);
                    return;
                }
            }
        }

        private int codeEnd(int code) {
            return code + 16 + data.getInt(code + 12) * 2;
        }

        private int next(int position, int end) throws IOException {
            int width = instructionWidth(position);
            if (width <= 0 || width > (end - position) / 2) {
                throw new IOException("Invalid DEX instruction width");
            }
            return position + width * 2;
        }

        private String literal(int position) throws IOException {
            return string(bytes[position] == 0x1a ? unsignedShort(position + 2) : data.getInt(position + 2));
        }

        private String fieldName(int field) throws IOException {
            return type(unsignedShort(field)) + "." + string(data.getInt(field + 4));
        }

        private static String className(String type) {
            return type.substring(1, type.length() - 1).replace('/', '.');
        }

        private String methodOwner(int index) throws IOException {
            return type(unsignedShort(methodIds + index * 8));
        }

        private String methodName(int index) throws IOException {
            return string(data.getInt(methodIds + index * 8 + 4));
        }

        private String shorty(int index) throws IOException {
            int proto = unsignedShort(methodIds + index * 8 + 2);
            return string(data.getInt(protoIds + proto * 12));
        }

        private String type(int index) throws IOException {
            return string(data.getInt(typeIds + index * 4));
        }

        private String string(int index) throws IOException {
            if (strings[index] == null) {
                ByteBuffer cursor = data.duplicate();
                cursor.position(data.getInt(stringIds + index * 4));
                readUleb128(cursor);
                int start = cursor.position();
                while (cursor.get() != 0) {
                    // The identifiers used by this matcher are ASCII, also valid MUTF-8.
                }
                strings[index] = new String(bytes, start, cursor.position() - start - 1, UTF_8);
            }
            return strings[index];
        }

        private int unsignedShort(int offset) {
            return data.getShort(offset) & 0xffff;
        }

        private int instructionWidth(int position) throws IOException {
            int instruction = unsignedShort(position);
            int opcode = instruction & 0xff;
            if (opcode == 0) {
                switch (instruction) {
                    case 0x0000:
                        return 1;
                    case 0x0100:
                        return 4 + unsignedShort(position + 2) * 2;
                    case 0x0200:
                        return 2 + unsignedShort(position + 2) * 4;
                    case 0x0300:
                        long size = (long) unsignedShort(position + 2) * (data.getInt(position + 4) & 0xffffffffL);
                        if (size > bytes.length) {
                            throw new IOException("Invalid DEX array payload");
                        }
                        return 4 + (int) ((size + 1) / 2);
                    default:
                        throw new IOException("Unsupported DEX payload");
                }
            }
            if (opcode <= 0x09) {
                return (opcode - 1) % 3 + 1;
            }
            if (opcode <= 0x12 || opcode == 0x1d || opcode == 0x1e
                    || opcode == 0x21 || opcode == 0x27 || opcode == 0x28
                    || (opcode >= 0x7b && opcode <= 0x8f)
                    || (opcode >= 0xb0 && opcode <= 0xcf)) {
                return 1;
            }
            if (opcode == 0x18) {
                return 5;
            }
            if (opcode == 0xfa || opcode == 0xfb) {
                return 4;
            }
            if (opcode == 0x14 || opcode == 0x17 || opcode == 0x1b
                    || (opcode >= 0x24 && opcode <= 0x26)
                    || (opcode >= 0x2a && opcode <= 0x2c)
                    || (opcode >= 0x6e && opcode <= 0x72)
                    || (opcode >= 0x74 && opcode <= 0x78)
                    || opcode == 0xfc || opcode == 0xfd) {
                return 3;
            }
            if ((opcode >= 0x13 && opcode <= 0x23) || opcode == 0x29
                    || (opcode >= 0x2d && opcode <= 0x3d)
                    || (opcode >= 0x44 && opcode <= 0x6d)
                    || (opcode >= 0x90 && opcode <= 0xaf)
                    || (opcode >= 0xd0 && opcode <= 0xe2)
                    || opcode == 0xfe || opcode == 0xff) {
                return 2;
            }
            throw new IOException("Unsupported DEX opcode: " + opcode);
        }

        private static int readUleb128(ByteBuffer cursor) throws IOException {
            int result = 0;
            for (int shift = 0; shift < 35; shift += 7) {
                int value = cursor.get() & 0xff;
                result |= (value & 0x7f) << shift;
                if ((value & 0x80) == 0) {
                    return result;
                }
            }
            throw new IOException("Invalid DEX ULEB128");
        }
    }
}
