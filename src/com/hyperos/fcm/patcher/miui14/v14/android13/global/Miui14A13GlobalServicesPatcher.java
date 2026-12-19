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
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.iface.reference.Reference;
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

            for (String en : entryNames) {
                if (en != null && en.contains("/")) {
                    result.success = false;
                    result.details = "Unsupported DEX v041 multi-DEX container entry '" + en
                        + "' in services.jar (fail-closed to prevent sub-DEX loss)";
                    System.err.println("  -> [FAIL] " + result.details);
                    return result;
                }
            }

            List<ClassDef> fcmFilterClassDefs = DexUtils.findClassesByPrefix(patcherJar, "Lcom/android/server/am/FcmWakeFilter;");
            if (!fcmFilterClassDefs.isEmpty()) {
                System.out.println("  -> [FOUND] Located " + fcmFilterClassDefs.size() + " FcmWakeFilter ClassDef(s) in patcher engine");
            } else {
                result.success = false;
                result.details = "FcmWakeFilter ClassDef not found in patcher engine; aborting to prevent unlinked bytecode";
                System.err.println("  -> [FAIL] " + result.details);
                return result;
            }

            String carrierEntryName = DexUtils.selectCarrierDexEntry(container);
            System.out.println("  -> [DEX-GUARD] Designated carrier entry for FcmWakeFilter: " + carrierEntryName);

            // Pre-scan max safe DEX API and duplicate class types across entries (ported ROM spill protection).
            int maxEntryApi = 0;
            Set<String> preSeenTypes = new HashSet<>();
            Set<String> duplicateTypes = new HashSet<>();
            for (String en : entryNames) {
                MultiDexContainer.DexEntry<? extends DexBackedDexFile> preEntry = container.getEntry(en);
                if (preEntry == null) continue;
                DexBackedDexFile preDex = preEntry.getDexFile();
                if (preDex.getOpcodes() != null) {
                    maxEntryApi = Math.max(maxEntryApi, preDex.getOpcodes().api);
                }
                for (ClassDef cd : preDex.getClasses()) {
                    String t = cd.getType();
                    if (!DexUtils.isFcmWakeFilterType(t) && !preSeenTypes.add(t)) {
                        duplicateTypes.add(t);
                    }
                }
            }
            int safeDetectedApi = Math.min(34, Math.max(29, maxEntryApi));
            Opcodes detectedOpcodes = Opcodes.forApi(safeDetectedApi);

            Map<String, byte[]> replacementDexMap = new HashMap<>();
            List<ClassDef> spilledClasses = new ArrayList<>();
            Map<String, Integer> spilledOriginDexIdx = new HashMap<>();
            boolean targetFound = false;
            int hookedMethodsCount = 0;
            int primaryHookedParamCount = 0;
            String v1HookedMethodName = "ActivityManagerService.broadcastIntentLocked";
            int amsOccurrences = 0;
            int firstAmsDexIdx = Integer.MAX_VALUE;
            boolean firstAmsHooked = false;
            String firstAmsMethodName = "ActivityManagerService.broadcastIntentLocked";
            int firstAmsParamCount = 0;

            List<String> orderedEntryNames = new ArrayList<>(entryNames);
            orderedEntryNames.sort(Comparator.comparingInt(DexUtils::parseDexIndex));
            if (orderedEntryNames.remove(carrierEntryName)) {
                orderedEntryNames.add(carrierEntryName);
            }

            for (String entryName : orderedEntryNames) {
                MultiDexContainer.DexEntry<? extends DexBackedDexFile> dexEntry = container.getEntry(entryName);
                if (dexEntry == null) continue;
                DexBackedDexFile dexFile = dexEntry.getDexFile();
                Opcodes rawEntryOpcodes = DexUtils.resolveOpcodes(dexFile, detectedOpcodes);
                int entryApi = rawEntryOpcodes != null ? rawEntryOpcodes.api : safeDetectedApi;
                int safeEntryApi = entryName.equals(carrierEntryName)
                    ? Math.min(34, Math.max(safeDetectedApi, entryApi))
                    : Math.min(34, Math.max(29, entryApi));
                Opcodes entryOpcodes = Opcodes.forApi(safeEntryApi);
                int curEntryDexIdx = DexUtils.parseDexIndex(entryName);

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
                        int curDexIdx = curEntryDexIdx;
                        if (amsOccurrences > 1) {
                            System.out.println("  -> [WARNING] Duplicate ActivityManagerService found in " + entryName
                                + " (ported ROM shadowing risk; ART loads lowest-index DEX first)");
                        } else {
                            System.out.println("  -> Located ActivityManagerService in " + entryName);
                        }
                        boolean hookedInThisClass = false;
                        String hookedMethodInClass = "ActivityManagerService.broadcastIntentLocked";
                        int hookedParamsInClass = 0;

                        List<Method> classMethods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            classMethods.add(m);
                        }

                        // Prefer broadcastIntentLockedTraced (the real A13 implementation behind the thin
                        // broadcastIntentLocked wrapper); fall back to broadcastIntentLocked when absent or ineligible.
                        String targetMethodName = "broadcastIntentLockedTraced";
                        int[] eligibleOut = new int[1];
                        int primaryIdx = findPrimaryBroadcastMethodIndex(classMethods, "broadcastIntentLockedTraced", eligibleOut);
                        if (primaryIdx < 0) {
                            targetMethodName = "broadcastIntentLocked";
                            primaryIdx = findPrimaryBroadcastMethodIndex(classMethods, "broadcastIntentLocked", eligibleOut);
                        }

                        if (eligibleOut[0] > 1 && primaryIdx >= 0) {
                            System.out.println("  -> Found " + eligibleOut[0]
                                + " " + targetMethodName + " overloads; hooking primary overload ("
                                + classMethods.get(primaryIdx).getParameterTypes().size() + " params) to avoid double-invocation");
                        }

                        List<Method> methods = new ArrayList<>(classMethods.size());
                        for (int i = 0; i < classMethods.size(); i++) {
                            Method m = classMethods.get(i);
                            if (i == primaryIdx) {
                                if (methodCallsFcmWakeFilter(m, "applyFlags")) {
                                    System.out.println("  -> [PASS] ActivityManagerService." + m.getName()
                                        + " already invokes FcmWakeFilter.applyFlags (idempotent skip)");
                                    methods.add(m);
                                    hookedMethodsCount++;
                                    hookedInThisClass = true;
                                    hookedMethodInClass = "ActivityManagerService." + targetMethodName;
                                    hookedParamsInClass = m.getParameterTypes().size();
                                    primaryHookedParamCount = hookedParamsInClass;
                                    v1HookedMethodName = hookedMethodInClass;
                                    continue;
                                }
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
                                hookedMethodInClass = "ActivityManagerService." + targetMethodName;
                                hookedParamsInClass = m.getParameterTypes().size();
                                primaryHookedParamCount = hookedParamsInClass;
                                v1HookedMethodName = hookedMethodInClass;
                            } else {
                                methods.add(m);
                            }
                        }

                        if (curDexIdx < firstAmsDexIdx) {
                            firstAmsDexIdx = curDexIdx;
                            firstAmsHooked = hookedInThisClass;
                            firstAmsMethodName = hookedMethodInClass;
                            firstAmsParamCount = hookedParamsInClass;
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
                        mergeSpilledWithPriority(classesList, curEntryDexIdx, spilledClasses, spilledOriginDexIdx);
                        dexModified = true;
                        System.out.println("  -> [PASS] Injected " + spilledClasses.size() + " spilled classes into carrier entry " + entryName);
                        spilledClasses.clear();
                    }
                }

                if (dexModified) {
                    int prevSpillSize = spilledClasses.size();
                    byte[] patchedBytes = DexUtils.writeDexWithSpill(
                        workDir, "patched_miui14_a13_global_services_", entryName, carrierEntryName,
                        classesList, spilledClasses, entryOpcodes,
                        t -> isProtectedClass(t) || duplicateTypes.contains(t));
                    for (int si = prevSpillSize; si < spilledClasses.size(); si++) {
                        spilledOriginDexIdx.putIfAbsent(spilledClasses.get(si).getType(), curEntryDexIdx);
                    }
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
                    carrierClasses, carrierEntryName, detectedOpcodes,
                    t -> isProtectedClass(t) || duplicateTypes.contains(t));
            }

            if (!spilledClasses.isEmpty()) {
                DexUtils.writeOverflowDexes(
                    workDir, "patched_miui14_a13_global_services_", entryNames, replacementDexMap,
                    spilledClasses, null, detectedOpcodes,
                    t -> isProtectedClass(t) || duplicateTypes.contains(t));
            }

            if (!targetFound || hookedMethodsCount == 0 || replacementDexMap.isEmpty()
                    || (firstAmsDexIdx != Integer.MAX_VALUE && !firstAmsHooked)) {
                result.details = "Target class " + TARGET_CLASS + " not found, no broadcastIntentLockedTraced/broadcastIntentLocked methods hooked, or shadowed copy unpatched in services.jar";
                return result;
            }

            // Release MultiDexContainer backing buffers before repacking to minimize peak heap under -Xmx512m.
            container = null;

            System.out.println("[MIUI 14 / A13 Global services.jar] Repacking with 4-byte DEX alignment...");
            AlignedJarRepacker.repackJar(sourceJar, replacementDexMap, destJar);

            result.success = true;
            result.v1_wake_flag = true;
            String reportMethod = firstAmsDexIdx != Integer.MAX_VALUE ? firstAmsMethodName : v1HookedMethodName;
            int reportParams = firstAmsDexIdx != Integer.MAX_VALUE ? firstAmsParamCount : primaryHookedParamCount;
            result.v1_note = hookedMethodsCount == 1
                ? reportMethod + " (primary overload, " + reportParams + " params)"
                : reportMethod + " (" + hookedMethodsCount + " overloads hooked)";
            result.v5_note = "N/A on MIUI 14 (no NotificationAttentionHelper)";
            result.v7_note = "N/A on MIUI 14 (no NotificationAttentionHelper)";
            result.details = "Vector 1 (Dynamic FCM Wake Filter Hook) successfully applied to MIUI 14 A13 Global services.jar";
            return result;

        } catch (Exception e) {
            result.success = false;
            result.details = "Exception during MIUI 14 A13 Global services.jar patching: " + e.getMessage();
            e.printStackTrace();
            return result;
        }
    }

    private static int findPrimaryBroadcastMethodIndex(List<Method> classMethods, String targetMethodName, int[] eligibleOut) {
        int primaryIdx = -1;
        int primaryParamCount = -1;
        boolean primaryHasCallingUid = false;
        int eligible = 0;
        for (int i = 0; i < classMethods.size(); i++) {
            Method m = classMethods.get(i);
            if (!m.getName().equals(targetMethodName) || m.getImplementation() == null) {
                continue;
            }
            int intentParamIdx = findIntentParamIndex(m);
            int totalRegs = m.getImplementation().getRegisterCount();
            int ownLocals = totalRegs - DexUtils.paramRegCount(m);
            if (intentParamIdx < 0 || ownLocals < 1
                    || DexUtils.paramRegister(m, totalRegs, intentParamIdx) < 0) {
                continue;
            }
            eligible++;
            int paramCount = m.getParameterTypes().size();
            int callingUidIdx = DexUtils.findCallingUidParamIndex(m, intentParamIdx);
            boolean hasCallingUid = callingUidIdx >= 0 && ownLocals >= 2
                && DexUtils.paramRegister(m, totalRegs, callingUidIdx) >= 0;
            if (paramCount > primaryParamCount
                    || (paramCount == primaryParamCount && hasCallingUid && !primaryHasCallingUid)) {
                primaryParamCount = paramCount;
                primaryHasCallingUid = hasCallingUid;
                primaryIdx = i;
            }
        }
        if (eligibleOut != null && eligibleOut.length > 0) {
            eligibleOut[0] = eligible;
        }
        return primaryIdx;
    }

    private static boolean methodCallsFcmWakeFilter(Method m, String... methodNames) {
        if (m == null || m.getImplementation() == null) return false;
        for (Instruction ins : m.getImplementation().getInstructions()) {
            if (!(ins instanceof ReferenceInstruction)) continue;
            Reference ref = ((ReferenceInstruction) ins).getReference();
            if (!(ref instanceof MethodReference)) continue;
            MethodReference mr = (MethodReference) ref;
            if (!"Lcom/android/server/am/FcmWakeFilter;".equals(mr.getDefiningClass())) continue;
            if (methodNames == null || methodNames.length == 0) return true;
            for (String name : methodNames) {
                if (name.equals(mr.getName())) return true;
            }
        }
        return false;
    }

    private static void mergeSpilledWithPriority(List<ClassDef> carrierClasses,
                                                 int carrierDexIdx,
                                                 List<ClassDef> spilledClasses,
                                                 Map<String, Integer> spilledOriginDexIdx) {
        Map<String, Integer> existingIndex = new HashMap<>();
        for (int i = 0; i < carrierClasses.size(); i++) {
            existingIndex.putIfAbsent(carrierClasses.get(i).getType(), i);
        }
        for (ClassDef sc : spilledClasses) {
            String t = sc.getType();
            Integer idx = existingIndex.get(t);
            if (idx == null) {
                existingIndex.put(t, carrierClasses.size());
                carrierClasses.add(sc);
            } else {
                int originIdx = spilledOriginDexIdx.getOrDefault(t, Integer.MAX_VALUE);
                if (originIdx < carrierDexIdx) {
                    carrierClasses.set(idx, sc);
                }
            }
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
