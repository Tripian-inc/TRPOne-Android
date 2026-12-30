package com.tripian.one.useragent

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.tripian.one.FakeSharedPreferences
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.lang.reflect.Field
import java.util.concurrent.Callable

/** A host application context with a package name, preferences and a scriptable [PackageManager]. */
class HostContext(private val packageInfo: Callable<PackageInfo>) : ContextWrapper(null) {
    private val preferences = FakeSharedPreferences()
    private val manager = FakePackageManagers.answering(packageInfo)

    override fun getPackageName(): String = "com.example.host"

    override fun getPackageManager(): PackageManager = manager

    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = preferences
}

/**
 * Creates a [PackageManager] that only answers `getPackageInfo(String, int)`. The class file is
 * emitted by hand because javac and kotlinc require every abstract member to be implemented and
 * the module has no mocking library.
 */
object FakePackageManagers {

    private const val NAME = "com/tripian/one/useragent/EmittedPackageManager"

    private val type: Class<*> by lazy {
        object : ClassLoader(FakePackageManagers::class.java.classLoader) {
            fun define(bytes: ByteArray): Class<*> = defineClass(NAME.replace('/', '.'), bytes, 0, bytes.size)
        }.define(classFile())
    }

    fun answering(answer: Callable<PackageInfo>): PackageManager =
        type.getConstructor(Callable::class.java).newInstance(answer) as PackageManager

    private fun classFile(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).apply {
            fun utf8(value: String) { writeByte(1); writeUTF(value) }
            fun classRef(name: Int) { writeByte(7); writeShort(name) }
            fun ref(tag: Int, first: Int, second: Int) { writeByte(tag); writeShort(first); writeShort(second) }
            fun method(name: Int, descriptor: Int, maxStack: Int, maxLocals: Int, code: IntArray) {
                writeShort(0x0001); writeShort(name); writeShort(descriptor); writeShort(1)
                writeShort(24); writeInt(12 + code.size); writeShort(maxStack); writeShort(maxLocals)
                writeInt(code.size); code.forEach { writeByte(it) }; writeShort(0); writeShort(0)
            }

            writeInt(0xCAFEBABE.toInt()); writeShort(0); writeShort(61); writeShort(25)
            utf8(NAME); classRef(1)
            utf8("android/content/pm/PackageManager"); classRef(3)
            utf8("java/util/concurrent/Callable"); classRef(5)
            utf8("<init>"); utf8("()V"); ref(12, 7, 8); ref(10, 4, 9)
            utf8("answer"); utf8("Ljava/util/concurrent/Callable;"); ref(12, 11, 12); ref(9, 2, 13)
            utf8("call"); utf8("()Ljava/lang/Object;"); ref(12, 15, 16); ref(11, 6, 17)
            utf8("android/content/pm/PackageInfo"); classRef(19)
            utf8("(Ljava/util/concurrent/Callable;)V")
            utf8("getPackageInfo"); utf8("(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;")
            utf8("Code")

            writeShort(0x0021); writeShort(2); writeShort(4); writeShort(0)
            writeShort(1); writeShort(0x0012); writeShort(11); writeShort(12); writeShort(0)
            writeShort(2)
            method(7, 21, 2, 2, intArrayOf(0x2a, 0xb7, 0, 10, 0x2a, 0x2b, 0xb5, 0, 14, 0xb1))
            method(22, 23, 1, 3, intArrayOf(0x2a, 0xb4, 0, 14, 0xb9, 0, 18, 1, 0, 0xc0, 0, 20, 0xb0))
            writeShort(0)
        }
        return bytes.toByteArray()
    }
}

/** Sets the `android.os.Build` values of the stub jar, which are null final statics on the JVM. */
object DeviceBuild {

    fun <T> with(manufacturer: String, model: String, release: String, block: () -> T): T {
        val values = listOf(
            Triple(Build::class.java, "MANUFACTURER", manufacturer),
            Triple(Build::class.java, "MODEL", model),
            Triple(Build.VERSION::class.java, "RELEASE", release),
        )
        val previous = values.map { (owner, name, value) -> swap(owner, name, value) }
        try {
            return block()
        } finally {
            values.zip(previous).forEach { (target, old) -> swap(target.first, target.second, old) }
        }
    }

    /** `sun.misc.Unsafe` is reached reflectively because unit tests compile against `android.jar`. */
    private fun swap(owner: Class<*>, name: String, value: String?): String? {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val field = owner.getDeclaredField(name)
        val long = Long::class.javaPrimitiveType
        val base = type.getMethod("staticFieldBase", Field::class.java).invoke(unsafe, field)
        val offset = type.getMethod("staticFieldOffset", Field::class.java).invoke(unsafe, field)
        val old = type.getMethod("getObject", Any::class.java, long).invoke(unsafe, base, offset) as String?
        type.getMethod("putObject", Any::class.java, long, Any::class.java).invoke(unsafe, base, offset, value)
        return old
    }
}

/**
 * Loads a private copy of every `com.tripian.one` class, so each call sees the SDK as a newly
 * started host process does: nothing cached in its singletons and nothing left behind for others.
 */
class FreshSdkClassLoader : ClassLoader(FreshSdkClassLoader::class.java.classLoader) {

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (!name.startsWith("com.tripian.one.")) return super.loadClass(name, resolve)
        synchronized(this) {
            findLoadedClass(name)?.let { return it }
            val bytes = parent.getResourceAsStream(name.replace('.', '/') + ".class")
                ?.use { it.readBytes() }
                ?: throw ClassNotFoundException(name)
            return defineClass(name, bytes, 0, bytes.size)
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun configListCall(
        context: Context,
        url: String,
        constructorArguments: Int,
        sdkVersion: String?,
        storedSession: String,
    ): Map<String, String?> {
        val scenario = loadClass("com.tripian.one.useragent.ConfigListScenario")
            .getConstructor(
                Context::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java,
            )
            .newInstance(context, url, constructorArguments, sdkVersion, storedSession)
        return (scenario as Callable<Map<String, String?>>).call()
    }
}
