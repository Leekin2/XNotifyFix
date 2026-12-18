package com.hyperos.fcm.patcher.miui14.v14.android13.global;

import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.builder.Label;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21t;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22x;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MultiDexContainer;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.hyperos.fcm.patcher.common.AlignedJarRepacker;
import com.hyperos.fcm.patcher.common.DexUtils;
import com.hyperos.fcm.patcher.common.PatchResult;

import java.io.File;
import java.util.*;

/**
 * Dedicated services.jar Patcher for MIUI 14 (Android 13 / SDK 33) Global.
 * Injects FcmWakeFilter 0x20 stopped-app wake hook into ActivityManagerService.broadcastIntentLocked
 * and places FcmWakeFilter into the carrier DEX entry with largest headroom.
 */
public class Miui14A13GlobalServicesPatcher {

    private static final String TARGET_CLASS = "Lcom/android/server/am/ActivityManagerService;";

    public static PatchResult patchServicesJar(File sourceJar, File destJar, File workDir, File patcherJar) {
        PatchResult result = new PatchResult();

        try {
            MultiDexContainer<? extends DexBackedDexFile> container =
                DexFileFactory.loadDexContainer(sourceJar, null);

            List<String> entryNames = container.getDexEntryNames();
            System.out.println("[MIUI 14 / A13 Global services.jar] Scanning Multi-DEX container (" + entryNames.size() + " DEX entries)...");

            List<ClassDef> fcmFilterClassDefs = DexUtils.findClassesByPrefix(patcherJar, "Lcom/android/server/am/FcmWakeFilter;");
            if (!fcmFilterClassDefs.isEmpty()) {
                System.out.println("  -> [FOUND] Located " + fcmFilterClassDefs.size() + " FcmWakeFilter ClassDef(s) in patcher engine");
            } else {
                System.out.println("  -> [WARNING] FcmWakeFilter ClassDef not found in patcher engine");
            }

            String carrierEntryName = DexUtils.selectCarrierDexEntry(container);
            System.out.println("  -> [DEX-GUARD] Designated carrier entry for FcmWakeFilter: " + carrierEntryName);

            Map<String, byte[]> replacementDexMap = new HashMap<>();
            List<ClassDef> spilledClasses = new ArrayList<>();
            Opcodes detectedOpcodes = null;
            boolean targetFound = false;
            int hookedMethodsCount = 0;
            int primaryHookedParamCount = 0;
            int amsOccurrences = 0;
            int firstAmsDexIdx = Integer.MAX_VALUE;
            boolean firstAmsHooked = false;

            List<String> orderedEntryNames = new ArrayList<>(entryNames);
            if (orderedEntryNames.remove(carrierEntryName)) {
                orderedEntryNames.add(carrierEntryName);
            }

            for (String entryName : orderedEntryNames) {
                MultiDexContainer.DexEntry<? extends DexBackedDexFile> dexEntry = container.getEntry(entryName);
                if (dexEntry == null) continue;
                DexBackedDexFile dexFile = dexEntry.getDexFile();
                Opcodes entryOpcodes = DexUtils.resolveOpcodes(dexFile, detectedOpcodes);
                if (detectedOpcodes == null) {
                    detectedOpcodes = entryOpcodes;
                }

                boolean dexModified = false;
                List<ClassDef> classesList = new ArrayList<>();

                for (ClassDef cd : dexFile.getClasses()) {
                    String type = cd.getType();
                    if (DexUtils.isFcmWakeFilterType(type)) {
                        // Strip any pre-existing FcmWakeFilter classes so re-patching is idempotent.
                        dexModified = true;
                        continue;
                    }

                    if (type.equals(TARGET_CLASS)) {
                        targetFound = true;
                        amsOccurrences++;
                        int curDexIdx = DexUtils.parseDexIndex(entryName);
                        if (amsOccurrences > 1) {
                            System.out.println("  -> [WARNING] Duplicate ActivityManagerService found in " + entryName
                                + " (ported ROM shadowing risk; ART loads lowest-index DEX first)");
                        } else {
                            System.out.println("  -> Located ActivityManagerService in " + entryName);
                        }
                        boolean hookedInThisClass = false;

                        List<Method> classMethods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            classMethods.add(m);
                        }

                        // Select only the primary (highest parameter count) matching broadcastIntentLocked
                        // overload so delegating wrapper overloads never double-invoke FcmWakeFilter.applyFlags.
                        int primaryIdx = -1;
                        int primaryParamCount = -1;
                        boolean primaryHasCallingUid = false;
                        int eligibleOverloads = 0;
                        for (int i = 0; i < classMethods.size(); i++) {
                            Method m = classMethods.get(i);
                            if (!m.getName().equals("broadcastIntentLocked") || m.getImplementation() == null) {
                                continue;
                            }
                            int intentParamIdx = findIntentParamIndex(m);
                            int totalRegs = m.getImplementation().getRegisterCount();
                            int ownLocals = totalRegs - DexUtils.paramRegCount(m);
                            if (intentParamIdx < 0 || ownLocals < 1
                                    || DexUtils.paramRegister(m, totalRegs, intentParamIdx) < 0) {
                                continue;
                            }
                            eligibleOverloads++;
                            int paramCount = m.getParameterTypes().size();
                            boolean hasCallingUid = DexUtils.findCallingUidParamIndex(m, intentParamIdx) >= 0;
                            if (paramCount > primaryParamCount
                                    || (paramCount == primaryParamCount && hasCallingUid && !primaryHasCallingUid)) {
                                primaryParamCount = paramCount;
                                primaryHasCallingUid = hasCallingUid;
                                primaryIdx = i;
                            }
                        }

                        if (eligibleOverloads > 1) {
                            System.out.println("  -> Found " + eligibleOverloads
                                + " broadcastIntentLocked overloads; hooking primary overload ("
                                + primaryParamCount + " params) to avoid double-invocation");
                        }

                        List<Method> methods = new ArrayList<>(classMethods.size());
                        for (int i = 0; i < classMethods.size(); i++) {
                            Method m = classMethods.get(i);
                            if (i == primaryIdx) {
                                int intentParamIdx = findIntentParamIndex(m);
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                int totalRegs = mut.getRegisterCount();
                                int ownLocals = totalRegs - DexUtils.paramRegCount(m);
                                int intentReg = DexUtils.paramRegister(m, totalRegs, intentParamIdx);

                                int callingUidParamIdx = DexUtils.findCallingUidParamIndex(m, intentParamIdx);
                                int callingUidReg = (callingUidParamIdx >= 0 && ownLocals >= 2)
                                    ? DexUtils.paramRegister(m, totalRegs, callingUidParamIdx)
                                    : -1;

                                Label endLabel = mut.newLabelForIndex(0);

                                int cur = 0;
                                // 1. move-object/from16 v0, intentReg
                                mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, intentReg));
                                // 2. if-eqz v0, :endLabel
                                mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, endLabel));
                                if (callingUidReg >= 0) {
                                    System.out.println("  -> Injecting FcmWakeFilter hook into ActivityManagerService." + m.getName()
                                        + " (" + m.getParameters().size() + " params, Intent reg: v" + intentReg
                                        + ", callingUid reg: v" + callingUidReg + ")");
                                    ImmutableMethodReference applyFlagsRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "applyFlags",
                                        Arrays.asList("Landroid/content/Intent;", "I"), "V");
                                    // 3. move/from16 v1, callingUidReg
                                    mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_FROM16, 1, callingUidReg));
                                    // 4. invoke-static {v0, v1}, FcmWakeFilter->applyFlags(Intent, int)V
                                    mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 2, 0, 1, 0, 0, 0, applyFlagsRef));
                                } else {
                                    System.out.println("  -> Injecting FcmWakeFilter hook into ActivityManagerService." + m.getName()
                                        + " (" + m.getParameters().size() + " params, Intent reg: v" + intentReg + ", 1-arg fallback)");
                                    ImmutableMethodReference applyFlagsRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "applyFlags",
                                        Collections.singletonList("Landroid/content/Intent;"), "V");
                                    // 3. invoke-static {v0}, FcmWakeFilter->applyFlags(Intent)V
                                    mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, applyFlagsRef));
                                }

                                methods.add(new ImmutableMethod(
                                    m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                    m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                dexModified = true;
                                hookedMethodsCount++;
                                hookedInThisClass = true;
                                primaryHookedParamCount = m.getParameterTypes().size();
                            } else {
                                methods.add(m);
                            }
                        }

                        if (curDexIdx < firstAmsDexIdx) {
                            firstAmsDexIdx = curDexIdx;
                            firstAmsHooked = hookedInThisClass;
                        }

                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));

                    } else {
                        classesList.add(cd);
                    }
                }

                // Inject FcmWakeFilter and any spilled classes into carrier entry
                if (entryName.equals(carrierEntryName)) {
                    if (!fcmFilterClassDefs.isEmpty()) {
                        classesList.addAll(fcmFilterClassDefs);
                        dexModified = true;
                        System.out.println("  -> [PASS] Injected " + fcmFilterClassDefs.size() + " FcmWakeFilter ClassDef(s) into carrier entry " + entryName);
                    }
                    if (!spilledClasses.isEmpty()) {
                        classesList.addAll(spilledClasses);
                        dexModified = true;
                        System.out.println("  -> [PASS] Injected " + spilledClasses.size() + " spilled classes into carrier entry " + entryName);
                        spilledClasses.clear();
                    }
                }

                if (dexModified) {
                    byte[] patchedBytes = DexUtils.writeDexWithSpill(
                        workDir, "patched_miui14_a13_global_services_", entryName, carrierEntryName,
                        classesList, spilledClasses, entryOpcodes, Miui14A13GlobalServicesPatcher::isProtectedClass);
                    replacementDexMap.put(entryName, patchedBytes);
                    System.out.println("  -> [PASS] Patched and buffered " + entryName + " (" + patchedBytes.length + " bytes)");
                }
            }

            // Synthesize newly allocated carrier/overflow DEX entry (or entries if > 64K spilled)
            if (!replacementDexMap.containsKey(carrierEntryName) && (!fcmFilterClassDefs.isEmpty() || !spilledClasses.isEmpty())) {
                List<ClassDef> carrierClasses = new ArrayList<>();
                carrierClasses.addAll(fcmFilterClassDefs);
                carrierClasses.addAll(spilledClasses);
                spilledClasses.clear();
                DexUtils.writeOverflowDexes(
                    workDir, "patched_miui14_a13_global_services_", entryNames, replacementDexMap,
                    carrierClasses, carrierEntryName, detectedOpcodes, Miui14A13GlobalServicesPatcher::isProtectedClass);
            }

            if (!spilledClasses.isEmpty()) {
                DexUtils.writeOverflowDexes(
                    workDir, "patched_miui14_a13_global_services_", entryNames, replacementDexMap,
                    spilledClasses, null, detectedOpcodes, Miui14A13GlobalServicesPatcher::isProtectedClass);
            }

            if (!targetFound || hookedMethodsCount == 0 || replacementDexMap.isEmpty()
                    || (firstAmsDexIdx != Integer.MAX_VALUE && !firstAmsHooked)) {
                result.details = "Target class " + TARGET_CLASS + " not found, no broadcastIntentLocked methods hooked, or shadowed copy unpatched in services.jar";
                return result;
            }

            // Release MultiDexContainer backing buffers before repacking to minimize peak heap under -Xmx512m.
            container = null;

            System.out.println("[MIUI 14 / A13 Global services.jar] Repacking with 4-byte DEX alignment...");
            AlignedJarRepacker.repackJar(sourceJar, replacementDexMap, destJar);

            result.success = true;
            result.v1_wake_flag = true;
            result.v1_note = hookedMethodsCount == 1
                ? "ActivityManagerService.broadcastIntentLocked (primary overload, " + primaryHookedParamCount + " params)"
                : "ActivityManagerService.broadcastIntentLocked (" + hookedMethodsCount + " overloads hooked)";
            result.details = "Vector 1 (Dynamic FCM Wake Filter Hook) successfully applied to MIUI 14 A13 Global services.jar";
            return result;

        } catch (Exception e) {
            result.success = false;
            result.details = "Exception during MIUI 14 A13 Global services.jar patching: " + e.getMessage();
            e.printStackTrace();
            return result;
        }
    }

    private static int findIntentParamIndex(Method m) {
        int pIdx = 0;
        for (CharSequence pt : m.getParameterTypes()) {
            if (pt.toString().equals("Landroid/content/Intent;")) {
                return pIdx;
            }
            pIdx++;
        }
        return -1;
    }

    private static boolean isProtectedClass(String type) {
        return TARGET_CLASS.equals(type) || DexUtils.isFcmWakeFilterType(type);
    }
}
