package com.evanchubbuck.manhunt.server;

import java.lang.classfile.ClassFile;
import java.lang.classfile.constantpool.*;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Path;
import java.util.jar.JarFile;
import org.bukkit.Server;
import org.bukkit.plugin.PluginDescriptionFile;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PackagingTest {
    @Test
    void packagedBytecodeResolvesOnSelectedApi() throws Exception {
        var loader = getClass().getClassLoader();
        boolean spigot = System.getProperty("api").startsWith("spigot");
        assertEquals(1, java.util.Collections.list(loader.getResources("org/bukkit/Server.class")).size());
        if (spigot) assertThrows(NoSuchMethodException.class, () -> Server.class.getMethod("getGlobalRegionScheduler"));
        var source = ManhuntPlugin.class.getProtectionDomain().getCodeSource().getLocation();
        try (var jar = new JarFile(Path.of(source.toURI()).toFile())) {
            var plugin = new PluginDescriptionFile(jar.getInputStream(jar.getEntry("plugin.yml")));
            assertEquals("Manhunt", plugin.getName());
            assertEquals("26.2", plugin.getAPIVersion());
            assertTrue(plugin.getCommands().containsKey("manhunt"));
            assertEquals(ManhuntPlugin.class.getName(), plugin.getMain());
            var yaml = new String(jar.getInputStream(jar.getEntry("plugin.yml")).readAllBytes());
            assertTrue(yaml.contains("folia-supported: true"));
            assertFalse(yaml.contains("${"));
            assertNotNull(jar.getEntry("com/evanchubbuck/manhunt/server/FoliaTasks.class"));
            for (var entry : jar.stream().filter(e -> e.getName().endsWith(".class")).toList()) {
                assertTrue(entry.getName().startsWith("com/evanchubbuck/manhunt/server/"));
                if (spigot && entry.getName().endsWith("/FoliaTasks.class")) continue;
                var model = ClassFile.of().parse(jar.getInputStream(entry).readAllBytes());
                assertEquals(69, model.majorVersion());
                Class.forName(model.thisClass().asInternalName().replace('/', '.'), false, loader).getDeclaredMethods();
                for (var constant : model.constantPool()) {
                    if (!(constant instanceof MemberRefEntry ref)) continue;
                    String name = ref.owner().asInternalName().replace('/', '.');
                    if (!name.startsWith("org.bukkit.") && !name.startsWith("io.papermc.")) continue;
                    Class<?> owner = Class.forName(name, false, loader);
                    String member = ref.name().stringValue();
                    String descriptor = ref.type().stringValue();
                    var lookup = MethodHandles.publicLookup();
                    if (ref instanceof FieldRefEntry) {
                        var type = MethodType.fromMethodDescriptorString("()" + descriptor, loader).returnType();
                        lookup.findStaticGetter(owner, member, type);
                    } else {
                        assertEquals(owner.isInterface(), ref instanceof InterfaceMethodRefEntry, name);
                        var type = MethodType.fromMethodDescriptorString(descriptor, loader);
                        if (member.equals("<init>")) lookup.findConstructor(owner, type);
                        else lookup.findVirtual(owner, member, type);
                    }
                }
            }
        }
    }
}
