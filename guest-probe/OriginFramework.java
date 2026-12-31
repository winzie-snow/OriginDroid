// SPDX-License-Identifier: GPL-3.0-only
import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;

/** Compiled into the guest DEX only. No Android stubs and no host class path. */
public final class OriginFramework {
    private static void mark(String line) {
        System.out.println(line);
        System.out.flush();
    }

    private static void checkMaps() throws IOException {
        boolean art = false;
        boolean runtime = false;
        boolean android = false;
        boolean binder = false;
        try (BufferedReader input = new BufferedReader(new FileReader("/proc/self/maps"))) {
            for (String row; (row = input.readLine()) != null;) {
                if (!row.contains(" r-x")) continue;
                art |= row.endsWith("/apex/com.android.art/lib64/libart.so");
                runtime |= row.endsWith("/system/lib64/libandroid_runtime.so");
                android |= row.endsWith("/system/lib64/libandroid.so");
                binder |= row.endsWith("/system/lib64/libbinder.so");
            }
        }
        if (!(art && runtime && binder)) throw new IllegalStateException("Missing guest framework mappings");
        if (!android) throw new IllegalStateException("Missing guest libandroid.so mapping");
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !args[0].matches("[0-9a-f]{32}")) throw new IllegalArgumentException();
        mark("OD24_ENTER");
        checkMaps();
        mark("OD24_MAPPINGS");
        // A disabled trace is normal. The public query must reach working JNI.
        Class<?> trace = Class.forName("android.os.Trace", true, null);
        if (!(trace.getMethod("isEnabled").invoke(null) instanceof Boolean))
            throw new IllegalStateException("Unexpected Trace.isEnabled result");
        mark("OD24_TRACE");
        Class<?> version = Class.forName("android.os.Build$VERSION", true, null);
        if (version.getField("SDK_INT").getInt(null) != 35) throw new IllegalStateException("Unexpected SDK");
        // Resolve the boot class without initializing it or calling its entry point.
        Class.forName("com.android.internal.os.ZygoteInit", false, null);
        mark("OD24_FRAMEWORK");

        Class<?> parcel = Class.forName("android.os.Parcel", true, null);
        Object p = parcel.getMethod("obtain").invoke(null);
        String result;
        try {
            parcel.getMethod("writeString", String.class).invoke(p, args[0]);
            parcel.getMethod("setDataPosition", int.class).invoke(p, 0);
            result = (String) parcel.getMethod("readString").invoke(p);
            if (!args[0].equals(result)) throw new IllegalStateException("Parcel mismatch");
        } finally {
            parcel.getMethod("recycle").invoke(p);
        }
        mark("OD24_PARCEL");
        Class<?> registry = Class.forName("android.os.ServiceManager", true, null);
        Class<?> binder = Class.forName("android.os.IBinder", true, null);
        Object remote = registry.getMethod("checkService", String.class).invoke(null, "manager");
        if (!binder.isInstance(remote) || !Boolean.TRUE.equals(binder.getMethod("pingBinder").invoke(remote)))
            throw new IllegalStateException("Missing manager reply");
        Object descriptor = binder.getMethod("getInterfaceDescriptor").invoke(remote);
        if (!"android.os.IServiceManager".equals(descriptor)) throw new IllegalStateException("Wrong manager");
        mark("OD24_OK " + new StringBuilder(result).reverse().toString() + " " + descriptor);
    }
}
