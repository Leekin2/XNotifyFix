package com.hyperos.fcm.patcher.hyperos.os3.android16.cn;

import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.builder.BuilderInstruction;
import com.android.tools.smali.dexlib2.builder.BuilderOffsetInstruction;
import com.android.tools.smali.dexlib2.builder.BuilderSwitchPayload;
import com.android.tools.smali.dexlib2.builder.BuilderTryBlock;
import com.android.tools.smali.dexlib2.builder.Label;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11n;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11x;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction20t;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21s;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21t;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22x;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction3rc;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderSwitchElement;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MultiDexContainer;
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction;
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
 * Dedicated services.jar Patcher for Xiaomi HyperOS 3.0 (Android 16 / SDK 36) China.
 * Preserves the exact, verified BroadcastController bytecode modification.
 */
public class Hyperos3A16CnServicesPatcher {

    public static PatchResult patchServicesJar(File sourceJar, File destJar, File workDir, File patcherJar) {
        PatchResult result = new PatchResult();

        try {
            MultiDexContainer<? extends DexBackedDexFile> container =
                DexFileFactory.loadDexContainer(sourceJar, null);

            List<String> entryNames = container.getDexEntryNames();
            System.out.println("[HyperOS 3.0 / A16 CN services.jar] Scanning Multi-DEX container (" + entryNames.size() + " DEX entries)...");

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
            boolean wakeHookInjected = false;
            String v1HookedMethodName = "BroadcastController.broadcastIntentLockedTraced";
            int firstBcDexIdx = Integer.MAX_VALUE;
            boolean firstBcHooked = false;
            int bcOccurrences = 0;

            // Process carrier entry last among existing entries so spilled classes land cleanly in it.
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

                    if (type.equals("Lcom/android/server/am/BroadcastController;")) {
                        targetFound = true;
                        bcOccurrences++;
                        int curDexIdx = DexUtils.parseDexIndex(entryName);
                        if (bcOccurrences > 1) {
                            System.out.println("  -> [WARNING] Duplicate BroadcastController found in " + entryName
                                + " (ported ROM shadowing risk; ART loads lowest-index DEX first)");
                        } else {
                            System.out.println("  -> Located BroadcastController in " + entryName);
                        }

                        // Prefer broadcastIntentLockedTraced; fall back to broadcastIntentLocked on early HyperOS 1.0 (A14).
                        boolean hasTracedMethod = false;
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("broadcastIntentLockedTraced") && m.getImplementation() != null) {
                                hasTracedMethod = true;
                                break;
                            }
                        }
                        String targetMethodName = hasTracedMethod ? "broadcastIntentLockedTraced" : "broadcastIntentLocked";
                        boolean hookedInThisClass = false;

                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals(targetMethodName)) {
                                int intentParamIdx = -1;
                                int pIdx = 0;
                                for (CharSequence pt : m.getParameterTypes()) {
                                    if (pt.toString().equals("Landroid/content/Intent;")) {
                                        intentParamIdx = pIdx;
                                        break;
                                    }
                                    pIdx++;
                                }

                                int ownLocals = m.getImplementation() == null ? 0
                                    : m.getImplementation().getRegisterCount() - DexUtils.paramRegCount(m);
                                if (intentParamIdx == -1 || m.getImplementation() == null || ownLocals < 1) {
                                    methods.add(m);
                                    continue;
                                }

                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                int totalRegs = mut.getRegisterCount();
                                int intentReg = DexUtils.paramRegister(m, totalRegs, intentParamIdx);
                                if (intentReg < 0) {
                                    methods.add(m);
                                    continue;
                                }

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
                                    System.out.println("  -> Injecting FcmWakeFilter hook into " + m.getName()
                                        + " (Intent reg: v" + intentReg + ", callingUid reg: v" + callingUidReg + ")");
                                    ImmutableMethodReference applyFlagsRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "applyFlags",
                                        Arrays.asList("Landroid/content/Intent;", "I"), "V");
                                    // 3. move/from16 v1, callingUidReg
                                    mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_FROM16, 1, callingUidReg));
                                    // 4. invoke-static {v0, v1}, FcmWakeFilter->applyFlags(Intent, int)V
                                    mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 2, 0, 1, 0, 0, 0, applyFlagsRef));
                                } else {
                                    System.out.println("  -> Injecting FcmWakeFilter hook into " + m.getName()
                                        + " (Intent reg: v" + intentReg + ", 1-arg fallback)");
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
                                wakeHookInjected = true;
                                hookedInThisClass = true;
                                v1HookedMethodName = "BroadcastController." + targetMethodName;
                            } else {
                                methods.add(m);
                            }
                        }

                        if (curDexIdx < firstBcDexIdx) {
                            firstBcDexIdx = curDexIdx;
                            firstBcHooked = hookedInThisClass;
                        }

                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));
                    } else if (type.equals("Lcom/android/server/notification/NotificationAttentionHelper;")) {
                        System.out.println("  -> Located NotificationAttentionHelper in " + entryName);

                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("shouldMuteNotificationLocked") && m.getImplementation() != null) {
                                // Wrap only the two mute reasons this module is meant to lift (group
                                // suppression, recently-noisy rate limit). Every other reason - Do Not
                                // Disturb, only-alert-once updates, silent posts, listener hints - stays stock.
                                String[] noteHolder = new String[1];
                                Method patched = wrapMuteReasons(m, noteHolder);
                                if (patched != null) {
                                    methods.add(patched);
                                    result.v5_group_alert_fix = true;
                                    result.v5_note = "NotificationAttentionHelper.shouldMuteNotificationLocked (" + noteHolder[0] + ")";
                                    dexModified = true;
                                } else {
                                    System.err.println("    -> [WARNING] group/rate-limit sites not found in shouldMuteNotificationLocked");
                                    methods.add(m);
                                }
                            } else if (m.getName().equals("buzzBeepBlinkLocked") && m.getImplementation() != null) {
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                List<BuilderInstruction> insns = mut.getInstructions();

                                int soundKeyIdx = -1;
                                int vibKeyIdx = -1;
                                int clearSoundIdx = -1;
                                int clearVibIdx = -1;

                                for (int i = 0; i < insns.size(); i++) {
                                    BuilderInstruction ins = insns.get(i);
                                    if (!(ins instanceof ReferenceInstruction)) continue;
                                    String str = ((ReferenceInstruction) ins).getReference().toString();
                                    if (soundKeyIdx == -1 && str.contains("mSoundNotificationKey")) {
                                        soundKeyIdx = i;
                                    } else if (soundKeyIdx >= 0 && vibKeyIdx == -1 && str.contains("mVibrateNotificationKey")) {
                                        vibKeyIdx = i;
                                    }
                                    if (soundKeyIdx >= 0 && str.contains("clearSoundLocked")) {
                                        clearSoundIdx = i;
                                    }
                                    if (vibKeyIdx >= 0 && str.contains("clearVibrateLocked")) {
                                        clearVibIdx = i;
                                    }
                                }

                                boolean hasClearSound = soundKeyIdx >= 0 && clearSoundIdx > soundKeyIdx;
                                boolean hasClearVib = vibKeyIdx > soundKeyIdx && clearVibIdx > vibKeyIdx;
                                int soundMoveIdx = -1;
                                int dstRegSound = -1;
                                int vibMoveIdx = -1;
                                int dstRegVib = -1;

                                if (hasClearSound && hasClearVib) {
                                    // Locate the move after mSoundNotificationKey (before mVibrateNotificationKey)
                                    // whose dst register survives into a boolean branch before clearSoundLocked().
                                    // This skips intermediate D8/R8 ternary scratch moves (e.g. HyperOS 4 v9 -> v16).
                                    for (int i = soundKeyIdx + 1; i < vibKeyIdx; i++) {
                                        BuilderInstruction ins = insns.get(i);
                                        Opcode op = ins.getOpcode();
                                        if (ins instanceof TwoRegisterInstruction
                                                && (op == Opcode.MOVE_FROM16 || op == Opcode.MOVE || op == Opcode.MOVE_16)) {
                                            int dst = ((TwoRegisterInstruction) ins).getRegisterA();
                                            if (dst >= 0 && dst < 256 && isUsedAsBooleanBranch(insns, i, dst, clearSoundIdx)) {
                                                soundMoveIdx = i;
                                                dstRegSound = dst;
                                                break;
                                            }
                                        }
                                    }

                                    int vibSearchEnd = Math.min(clearVibIdx, vibKeyIdx + 24);
                                    for (int i = vibKeyIdx + 1; i < vibSearchEnd; i++) {
                                        BuilderInstruction ins = insns.get(i);
                                        Opcode op = ins.getOpcode();
                                        if (ins instanceof TwoRegisterInstruction
                                                && (op == Opcode.MOVE_FROM16 || op == Opcode.MOVE || op == Opcode.MOVE_16)) {
                                            int dst = ((TwoRegisterInstruction) ins).getRegisterA();
                                            if (dst >= 0 && dst < 256 && dst != dstRegSound
                                                    && isUsedAsBooleanBranch(insns, i, dst, clearVibIdx)) {
                                                vibMoveIdx = i;
                                                dstRegVib = dst;
                                                break;
                                            }
                                        }
                                    }
                                }

                                if (hasClearSound && hasClearVib && soundMoveIdx != -1 && vibMoveIdx != -1 && soundMoveIdx < vibMoveIdx) {
                                    ImmutableMethodReference wrapRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "shouldCancelEffectsOnUpdate",
                                        Collections.singletonList("Z"), "Z");

                                    if (canHookClearGate(mut, insns, clearSoundIdx, dstRegSound)
                                            && canHookClearGate(mut, insns, clearVibIdx, dstRegVib)) {
                                        // Preferred exact gate hook: runs ONLY when wasSound && !hasValidSound
                                        // (just before clearSoundLocked / clearVibrateLocked), so anti_mute_saved
                                        // only counts genuine abort races instead of every same-key update.
                                        System.out.println("    -> Injecting FcmWakeFilter.shouldCancelEffectsOnUpdate at clearSound/clearVibrate gates (clearSoundIdx="
                                            + clearSoundIdx + " cond=v" + dstRegSound + ", clearVibIdx=" + clearVibIdx + " cond=v" + dstRegVib + ")");
                                        Label skipVibLabel = mut.newLabelForIndex(clearVibIdx + 1);
                                        Label skipSoundLabel = mut.newLabelForIndex(clearSoundIdx + 1);

                                        // Insert higher index (clearVibrateLocked) first so clearSoundIdx stays valid.
                                        mut.addInstruction(clearVibIdx, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, dstRegVib, 1, wrapRef));
                                        mut.addInstruction(clearVibIdx + 1, new BuilderInstruction11x(Opcode.MOVE_RESULT, dstRegVib));
                                        mut.addInstruction(clearVibIdx + 2, new BuilderInstruction21t(Opcode.IF_EQZ, dstRegVib, skipVibLabel));

                                        mut.addInstruction(clearSoundIdx, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, dstRegSound, 1, wrapRef));
                                        mut.addInstruction(clearSoundIdx + 1, new BuilderInstruction11x(Opcode.MOVE_RESULT, dstRegSound));
                                        mut.addInstruction(clearSoundIdx + 2, new BuilderInstruction21t(Opcode.IF_EQZ, dstRegSound, skipSoundLabel));
                                    } else {
                                        System.out.println("    -> Injecting FcmWakeFilter.shouldCancelEffectsOnUpdate into buzzBeepBlinkLocked (soundIdx="
                                            + soundMoveIdx + " dst=v" + dstRegSound + ", vibIdx=" + vibMoveIdx + " dst=v" + dstRegVib + ")");

                                        // Fallback: hook AFTER each move on dstReg (registerA) using INVOKE_STATIC_RANGE (3rc)
                                        // so: (1) registers >= 16 never crash, (2) srcReg is never clobbered,
                                        // and (3) any branch label targeting the move still executes our hook.
                                        // Insert higher index (vib) first so soundMoveIdx stays valid.
                                        mut.addInstruction(vibMoveIdx + 1, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, dstRegVib, 1, wrapRef));
                                        mut.addInstruction(vibMoveIdx + 2, new BuilderInstruction11x(Opcode.MOVE_RESULT, dstRegVib));

                                        mut.addInstruction(soundMoveIdx + 1, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, dstRegSound, 1, wrapRef));
                                        mut.addInstruction(soundMoveIdx + 2, new BuilderInstruction11x(Opcode.MOVE_RESULT, dstRegSound));
                                    }

                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                    result.v7_anti_mute_update = true;
                                    result.v7_note = "NotificationAttentionHelper.buzzBeepBlinkLocked (Anti-Mute On Update)";
                                    dexModified = true;
                                    System.out.println("    -> [PASS] Hooked buzzBeepBlinkLocked sound & vibration abort race with FcmWakeFilter");
                                } else {
                                    System.err.println("    -> [WARNING] sound/vib boolean branch moves or clearSound/clearVibrate context not found in buzzBeepBlinkLocked");
                                    methods.add(m);
                                }
                            } else if (m.getName().equals("playSound") && m.getImplementation() != null) {
                                Method patchedPlay = hookPlaySound(m);
                                if (patchedPlay != null) {
                                    methods.add(patchedPlay);
                                    result.v14_playsound_unthrottle = true;
                                    result.v14_note = "NotificationAttentionHelper.playSound (Focus & isDenied Gate Bypass)";
                                    dexModified = true;
                                    System.out.println("    -> [PASS] Hooked NotificationAttentionHelper.playSound with unthrottled focus and denied bypass");
                                } else {
                                    System.err.println("    -> [WARNING] safe playSound hook sites/dead scratch register not found");
                                    methods.add(m);
                                }
                            } else {
                                methods.add(m);
                            }
                        }

                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));
                    } else {
                        classesList.add(cd);
                    }
                }

                // Inject FcmWakeFilter and any spilled classes into designated carrier entry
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
                        workDir, "patched_hyperos3_a16_cn_", entryName, carrierEntryName,
                        classesList, spilledClasses, entryOpcodes, Hyperos3A16CnServicesPatcher::isProtectedClass);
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
                    workDir, "patched_hyperos3_a16_cn_", entryNames, replacementDexMap,
                    carrierClasses, carrierEntryName, detectedOpcodes, Hyperos3A16CnServicesPatcher::isProtectedClass);
            }

            // If carrier entry itself spilled classes, allocate classes(N+1).dex (splitting safely if needed)
            if (!spilledClasses.isEmpty()) {
                DexUtils.writeOverflowDexes(
                    workDir, "patched_hyperos3_a16_cn_", entryNames, replacementDexMap,
                    spilledClasses, null, detectedOpcodes, Hyperos3A16CnServicesPatcher::isProtectedClass);
            }

            if (!targetFound || replacementDexMap.isEmpty()) {
                result.details = "Target class Lcom/android/server/am/BroadcastController; not found in services.jar";
                return result;
            }
            if (!wakeHookInjected || (firstBcDexIdx != Integer.MAX_VALUE && !firstBcHooked)) {
                result.details = "BroadcastController.broadcastIntentLockedTraced/broadcastIntentLocked(..., Intent, ...) not found or shadowed copy unpatched in services.jar";
                return result;
            }

            // Release MultiDexContainer backing buffers before repacking to minimize peak heap under -Xmx512m.
            container = null;

            System.out.println("[HyperOS 3.0 / A16 CN services.jar] Repacking with 4-byte DEX alignment...");
            AlignedJarRepacker.repackJar(sourceJar, replacementDexMap, destJar);

            List<String> applied = new ArrayList<>();
            applied.add("1");
            if (result.v5_group_alert_fix) applied.add("5");
            if (result.v7_anti_mute_update) applied.add("7");
            if (result.v14_playsound_unthrottle) applied.add("14");

            result.success = true;
            result.v1_wake_flag = true;
            result.v1_note = v1HookedMethodName;
            result.details = "Vectors " + String.join(", ", applied) + " successfully applied to HyperOS CN services.jar";
            return result;

        } catch (Exception e) {
            result.success = false;
            result.details = "Exception during HyperOS 3.0 A16 CN services.jar patching: " + e.getMessage();
            e.printStackTrace();
            return result;
        }
    }

    private static boolean isProtectedClass(String type) {
        return "Lcom/android/server/am/BroadcastController;".equals(type)
            || "Lcom/android/server/notification/NotificationAttentionHelper;".equals(type)
            || DexUtils.isFcmWakeFilterType(type);
    }

    /**
     * Safely hooks the two alert-sound rejection gates inside NotificationAttentionHelper.playSound:
     *   1) Focus / NotifAttentionHelper check (IF_NEZ -> focusPassLabel)
     *   2) isDeniedPlaySound check (IF_EQZ -> playLabel)
     * Enforces bounds, exact branch opcode polarity, descending insertion order, getSbn() null-check,
     * and conservative CFG liveness proof that the scratch register is dead before clobbering it.
     */
    private static Method hookPlaySound(Method m) {
        MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
        List<BuilderInstruction> insns = mut.getInstructions();

        int checkPlayIdx = -1;
        int deniedIdx = -1;
        for (int i = 0; i < insns.size(); i++) {
            BuilderInstruction ins = insns.get(i);
            if (ins instanceof ReferenceInstruction) {
                String ref = ((ReferenceInstruction) ins).getReference().toString();
                if (ref.contains("NotifAttentionHelper") && checkPlayIdx == -1) {
                    checkPlayIdx = i + 1; // if-nez vShouldPlay, :focusPassLabel
                } else if (ref.contains("isDeniedPlaySound") && deniedIdx == -1) {
                    deniedIdx = i + 2; // if-eqz vDenied, :playLabel
                }
            }
        }

        int totalRegs = mut.getRegisterCount();
        int playLocals = totalRegs - DexUtils.paramRegCount(m);
        int recordReg = DexUtils.paramTypeIs(m, 0, "Lcom/android/server/notification/NotificationRecord;")
            ? DexUtils.paramRegister(m, totalRegs, 0) : -1;

        if (checkPlayIdx < 0 || deniedIdx < 0 || checkPlayIdx == deniedIdx
                || checkPlayIdx + 1 >= insns.size() || deniedIdx + 1 >= insns.size()
                || playLocals < 1 || recordReg < 0 || recordReg >= 16) {
            return null;
        }

        BuilderInstruction checkIns = insns.get(checkPlayIdx);
        BuilderInstruction deniedIns = insns.get(deniedIdx);
        if (!(checkIns instanceof BuilderInstruction21t) || checkIns.getOpcode() != Opcode.IF_NEZ
                || !(deniedIns instanceof BuilderInstruction21t) || deniedIns.getOpcode() != Opcode.IF_EQZ) {
            return null;
        }

        BuilderInstruction21t checkBranch = (BuilderInstruction21t) checkIns;
        BuilderInstruction21t deniedBranch = (BuilderInstruction21t) deniedIns;
        int shouldPlayReg = checkBranch.getRegisterA();
        int deniedReg = deniedBranch.getRegisterA();
        Label focusPassLabel = checkBranch.getTarget();
        Label playLabel = deniedBranch.getTarget();
        int focusPassIdx = focusPassLabel.getLocation().getIndex();
        int playIdx = playLabel.getLocation().getIndex();

        int focusScratch = findDeadScratchReg(mut, playLocals, recordReg, checkPlayIdx + 1, focusPassIdx, shouldPlayReg);
        int deniedScratch = findDeadScratchReg(mut, playLocals, recordReg, deniedIdx + 1, playIdx, deniedReg);
        if (focusScratch < 0 || deniedScratch < 0) {
            System.err.println("    -> [SKIP] playSound has no provably dead local scratch register (<16) at gate(s) (focus="
                + focusScratch + ", denied=" + deniedScratch + ")");
            return null;
        }

        ImmutableMethodReference getSbnRef = new ImmutableMethodReference(
            "Lcom/android/server/notification/NotificationRecord;", "getSbn",
            Collections.emptyList(), "Landroid/service/notification/StatusBarNotification;");
        ImmutableMethodReference getPkgRef = new ImmutableMethodReference(
            "Landroid/service/notification/StatusBarNotification;", "getPackageName",
            Collections.emptyList(), "Ljava/lang/String;");
        ImmutableMethodReference bypassRef = new ImmutableMethodReference(
            "Lcom/android/server/am/FcmWakeFilter;", "shouldBypassAlertRateLimit",
            Collections.singletonList("Ljava/lang/String;"), "Z");

        // Sort sites in descending index order so the higher insertion never shifts the lower index.
        int[][] sites = deniedIdx > checkPlayIdx
            ? new int[][] { {deniedIdx, deniedScratch, deniedReg, 0}, {checkPlayIdx, focusScratch, shouldPlayReg, 1} }
            : new int[][] { {checkPlayIdx, focusScratch, shouldPlayReg, 1}, {deniedIdx, deniedScratch, deniedReg, 0} };
        Label[] targets = deniedIdx > checkPlayIdx
            ? new Label[] { playLabel, focusPassLabel }
            : new Label[] { focusPassLabel, playLabel };

        for (int s = 0; s < sites.length; s++) {
            int gateIdx = sites[s][0];
            int scratch = sites[s][1];
            int gateReg = sites[s][2];
            int passVal = sites[s][3];
            Label passTarget = targets[s];

            Label condFail = mut.newLabelForIndex(gateIdx + 1);
            int cur = gateIdx + 1;
            mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, recordReg, condFail));
            mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, recordReg, 0, 0, 0, 0, getSbnRef));
            mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, scratch));
            mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, scratch, condFail));
            mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, scratch, 0, 0, 0, 0, getPkgRef));
            mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, scratch));
            mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, scratch, 0, 0, 0, 0, bypassRef));
            mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, scratch));
            mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, scratch, condFail));
            mut.addInstruction(cur++, gateReg < 16
                ? new BuilderInstruction11n(Opcode.CONST_4, gateReg, passVal)
                : new BuilderInstruction21s(Opcode.CONST_16, gateReg, passVal));
            mut.addInstruction(cur++, new BuilderInstruction20t(Opcode.GOTO_16, passTarget));
        }

        return new ImmutableMethod(
            m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
            m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
    }

    private static int findDeadScratchReg(MutableMethodImplementation mut, int playLocals, int recordReg,
            int fallIdx, int passIdx, int gateReg) {
        int limit = Math.min(16, playLocals);
        // Prefer gateReg itself if it is a local < 16 (it is overwritten with passVal on the pass path).
        if (gateReg >= 0 && gateReg < limit && gateReg != recordReg && isRegisterDeadAt(mut, fallIdx, gateReg)) {
            return gateReg;
        }
        for (int r = 0; r < limit; r++) {
            if (r == recordReg) continue;
            if (!isRegisterDeadAt(mut, fallIdx, r)) continue;
            if (r == gateReg || isRegisterDeadAt(mut, passIdx, r)) {
                return r;
            }
        }
        return -1;
    }

    /**
     * Conservative forward CFG liveness check: returns true only when every reachable path
     * (including enclosing try/catch handlers) from startIdx overwrites or exits without reading reg.
     */
    private static boolean isRegisterDeadAt(MutableMethodImplementation mut, int startIdx, int reg) {
        List<BuilderInstruction> insns = mut.getInstructions();
        List<BuilderTryBlock> tryBlocks = mut.getTryBlocks();
        int n = insns.size();
        if (startIdx < 0 || startIdx >= n) return false;

        BitSet visited = new BitSet(n);
        Deque<Integer> work = new ArrayDeque<>();
        work.add(startIdx);
        // Our injected INVOKE_* instructions sit right before startIdx and can throw;
        // unconditionally seed any catch handler covering startIdx even if startIdx itself cannot throw.
        if (tryBlocks != null) {
            for (BuilderTryBlock tb : tryBlocks) {
                int sIdx = tb.start.getLocation().getIndex();
                int eIdx = tb.end.getLocation().getIndex();
                if (startIdx >= sIdx && startIdx < eIdx) {
                    work.add(tb.exceptionHandler.getHandler().getLocation().getIndex());
                }
            }
        }

        while (!work.isEmpty()) {
            int pc = work.poll();
            if (pc < 0 || pc >= n || visited.get(pc)) continue;
            visited.set(pc);

            BuilderInstruction ins = insns.get(pc);
            Opcode op = ins.getOpcode();

            // Check read operands first
            if (ins instanceof FiveRegisterInstruction) {
                FiveRegisterInstruction fri = (FiveRegisterInstruction) ins;
                int rc = fri.getRegisterCount();
                if ((rc > 0 && fri.getRegisterC() == reg)
                        || (rc > 1 && fri.getRegisterD() == reg)
                        || (rc > 2 && fri.getRegisterE() == reg)
                        || (rc > 3 && fri.getRegisterF() == reg)
                        || (rc > 4 && fri.getRegisterG() == reg)) {
                    return false;
                }
            }
            if (ins instanceof RegisterRangeInstruction) {
                RegisterRangeInstruction rri = (RegisterRangeInstruction) ins;
                int start = rri.getStartRegister();
                if (rri.getRegisterCount() > 0 && reg >= start && reg < start + rri.getRegisterCount()) {
                    return false;
                }
            }
            if (ins instanceof ThreeRegisterInstruction) {
                int rC = ((ThreeRegisterInstruction) ins).getRegisterC();
                if (rC == reg || (isWideOpReg(op, 2) && rC + 1 == reg)) return false;
            }
            if (ins instanceof TwoRegisterInstruction) {
                int rB = ((TwoRegisterInstruction) ins).getRegisterB();
                if (rB == reg || (isWideOpReg(op, 1) && rB + 1 == reg)) return false;
            }
            if (ins instanceof OneRegisterInstruction) {
                int rA = ((OneRegisterInstruction) ins).getRegisterA();
                boolean readsA = !op.setsRegister() || op.name().endsWith("_2ADDR");
                if (readsA && (rA == reg || (op.setsWideRegister() && rA + 1 == reg) || (isWideOpReg(op, 0) && rA + 1 == reg))) {
                    return false;
                }
            }

            // Enqueue catch handlers before checking kill, because a throwing instruction leaves rA unwritten.
            if (op.canThrow() && tryBlocks != null) {
                for (BuilderTryBlock tb : tryBlocks) {
                    int sIdx = tb.start.getLocation().getIndex();
                    int eIdx = tb.end.getLocation().getIndex();
                    if (pc >= sIdx && pc < eIdx) {
                        work.add(tb.exceptionHandler.getHandler().getLocation().getIndex());
                    }
                }
            }

            // Pure write to reg kills it along normal fall-through/successor paths.
            if (ins instanceof OneRegisterInstruction && op.setsRegister() && !op.name().endsWith("_2ADDR")) {
                int rA = ((OneRegisterInstruction) ins).getRegisterA();
                if (rA == reg || (op.setsWideRegister() && rA + 1 == reg)) {
                    continue;
                }
            }

            if (ins instanceof BuilderOffsetInstruction) {
                int targetIdx = ((BuilderOffsetInstruction) ins).getTarget().getLocation().getIndex();
                if (op == Opcode.PACKED_SWITCH || op == Opcode.SPARSE_SWITCH) {
                    if (targetIdx < 0 || targetIdx >= n || !(insns.get(targetIdx) instanceof BuilderSwitchPayload)) {
                        return false;
                    }
                    BuilderSwitchPayload payload = (BuilderSwitchPayload) insns.get(targetIdx);
                    for (BuilderSwitchElement el : payload.getSwitchElements()) {
                        work.add(el.getTarget().getLocation().getIndex());
                    }
                    if (op.canContinue()) work.add(pc + 1);
                } else {
                    work.add(targetIdx);
                    if (op.canContinue()) work.add(pc + 1);
                }
            } else if (op.canContinue()) {
                work.add(pc + 1);
            }
        }
        return true;
    }

    private static boolean canHookClearGate(MutableMethodImplementation mut,
                                            List<BuilderInstruction> insns,
                                            int clearIdx,
                                            int condReg) {
        if (clearIdx < 2 || clearIdx + 1 >= insns.size()) return false;
        if (condReg < 0 || condReg >= 256) return false;
        if (!insns.get(clearIdx).getLocation().getLabels().isEmpty()) return false;
        BuilderInstruction g1 = insns.get(clearIdx - 2);
        BuilderInstruction g2 = insns.get(clearIdx - 1);
        if (!(g1 instanceof BuilderInstruction21t) || !(g2 instanceof BuilderInstruction21t)) return false;
        BuilderInstruction21t b1 = (BuilderInstruction21t) g1;
        BuilderInstruction21t b2 = (BuilderInstruction21t) g2;
        Opcode op1 = b1.getOpcode();
        Opcode op2 = b2.getOpcode();
        if ((op1 != Opcode.IF_EQZ && op1 != Opcode.IF_NEZ) || (op2 != Opcode.IF_EQZ && op2 != Opcode.IF_NEZ)) {
            return false;
        }
        int skipIdx = clearIdx + 1;
        if (b1.getTarget().getLocation().getIndex() != skipIdx
                || b2.getTarget().getLocation().getIndex() != skipIdx) {
            return false;
        }
        boolean checksCondReg = (op1 == Opcode.IF_EQZ && b1.getRegisterA() == condReg)
            || (op2 == Opcode.IF_EQZ && b2.getRegisterA() == condReg);
        if (!checksCondReg) return false;
        return isRegisterDeadAt(mut, clearIdx, condReg);
    }

    private static boolean isUsedAsBooleanBranch(List<BuilderInstruction> insns, int moveIdx, int dstReg, int limitIdx) {
        int end = Math.min(insns.size(), limitIdx);
        for (int i = moveIdx + 1; i < end; i++) {
            BuilderInstruction ins = insns.get(i);
            Opcode op = ins.getOpcode();
            if (ins instanceof BuilderInstruction21t
                    && (op == Opcode.IF_EQZ || op == Opcode.IF_NEZ)
                    && ((BuilderInstruction21t) ins).getRegisterA() == dstReg) {
                return true;
            }
            if (ins instanceof OneRegisterInstruction && op.setsRegister()
                    && !op.name().endsWith("_2ADDR")) {
                int regA = ((OneRegisterInstruction) ins).getRegisterA();
                if (regA == dstReg || (isWideOpReg(op, 0) && regA + 1 == dstReg)) {
                    return false;
                }
            }
        }
        return false;
    }

    private static boolean isWideOpReg(Opcode op, int operandPos) {
        String name = op.name();
        if (operandPos == 0) {
            return name.contains("_WIDE") || name.endsWith("_LONG") || name.endsWith("_DOUBLE")
                || name.endsWith("_LONG_2ADDR") || name.endsWith("_DOUBLE_2ADDR");
        }
        if (operandPos == 1) {
            if (name.startsWith("SHL_LONG_2ADDR") || name.startsWith("SHR_LONG_2ADDR") || name.startsWith("USHR_LONG_2ADDR")) {
                return false;
            }
            return name.startsWith("MOVE_WIDE") || name.startsWith("LONG_TO_") || name.startsWith("DOUBLE_TO_")
                || name.equals("CMP_LONG") || name.equals("CMPL_DOUBLE") || name.equals("CMPG_DOUBLE")
                || name.endsWith("_LONG") || name.endsWith("_DOUBLE")
                || name.endsWith("_LONG_2ADDR") || name.endsWith("_DOUBLE_2ADDR");
        }
        // operandPos == 2 (rC)
        if (name.startsWith("SHL_LONG") || name.startsWith("SHR_LONG") || name.startsWith("USHR_LONG")) {
            return false;
        }
        return name.equals("CMP_LONG") || name.equals("CMPL_DOUBLE") || name.equals("CMPG_DOUBLE")
            || name.endsWith("_LONG") || name.endsWith("_DOUBLE");
    }

    /**
     * In shouldMuteNotificationLocked, routes two stock decisions through FcmWakeFilter:
     *   suppressAlertingDueToGrouping() -> FcmWakeFilter.shouldSuppressGrouping(Z)Z   (GROUP_ALERT_BYPASS)
     *   isAlertRateLimited(pkg)         -> FcmWakeFilter.filterAlertRateLimited(ZLjava/lang/String;)Z (UNTHROTTLE_ALERT)
     * Each wrap rewrites only the register the stock code just produced, right after its
     * move-result, so no other mute reason (DND, only-alert-once, silent) is touched.
     * Returns null when neither site can be wrapped safely.
     */
    private static Method wrapMuteReasons(Method m, String[] noteOut) {
        MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
        List<BuilderInstruction> insns = mut.getInstructions();
        int groupIdx = -1, groupReg = -1, rateIdx = -1, rateReg = -1, ratePkgReg = -1;
        for (int i = 0; i + 1 < insns.size(); i++) {
            BuilderInstruction ins = insns.get(i);
            boolean is35c = ins instanceof BuilderInstruction35c;
            boolean is3rc = ins instanceof BuilderInstruction3rc;
            if (!is35c && !is3rc) continue;
            Reference ref = ((ReferenceInstruction) ins).getReference();
            if (!(ref instanceof MethodReference)) continue;
            MethodReference mr = (MethodReference) ref;
            BuilderInstruction next = insns.get(i + 1);
            if (next.getOpcode() != Opcode.MOVE_RESULT) continue;
            int resReg = ((OneRegisterInstruction) next).getRegisterA();
            if (resReg < 0 || resReg >= 256) continue;
            if (groupIdx == -1 && mr.getName().equals("suppressAlertingDueToGrouping")
                    && mr.getReturnType().equals("Z") && mr.getParameterTypes().isEmpty()) {
                groupIdx = i + 1;
                groupReg = resReg;
            } else if (rateIdx == -1 && mr.getName().equals("isAlertRateLimited") && mr.getReturnType().equals("Z")
                    && mr.getParameterTypes().size() == 1
                    && mr.getParameterTypes().get(0).toString().equals("Ljava/lang/String;")) {
                int regCount = is35c ? ((BuilderInstruction35c) ins).getRegisterCount() : ((BuilderInstruction3rc) ins).getRegisterCount();
                int pkgReg = is35c ? ((BuilderInstruction35c) ins).getRegisterD() : (((BuilderInstruction3rc) ins).getStartRegister() + 1);
                // Guard resReg != pkgReg: if move-result overwrote the dead String pkg register with a boolean,
                // passing {resReg, pkgReg} to filterAlertRateLimited(Z, String) would trigger ART VerifyError.
                boolean canCall = regCount == 2 && resReg != pkgReg
                    && ((resReg < 16 && pkgReg < 16) || (pkgReg == resReg + 1));
                if (canCall) {
                    rateIdx = i + 1;
                    rateReg = resReg;
                    ratePkgReg = pkgReg;
                } else if (resReg == pkgReg) {
                    System.err.println("    -> [SKIP] isAlertRateLimited reuses pkg register v" + pkgReg
                        + " for move-result; skipping wrapper to avoid ART VerifyError");
                }
            }
        }
        if (groupIdx == -1 && rateIdx == -1) return null;
        ImmutableMethodReference groupRef = new ImmutableMethodReference(
            "Lcom/android/server/am/FcmWakeFilter;", "shouldSuppressGrouping",
            Collections.singletonList("Z"), "Z");
        ImmutableMethodReference rateRef = new ImmutableMethodReference(
            "Lcom/android/server/am/FcmWakeFilter;", "filterAlertRateLimited",
            Arrays.asList("Z", "Ljava/lang/String;"), "Z");
        // Insert at the higher index first so the lower one stays valid.
        int[][] sites = groupIdx > rateIdx
            ? new int[][] { {groupIdx, groupReg, -1}, {rateIdx, rateReg, ratePkgReg} }
            : new int[][] { {rateIdx, rateReg, ratePkgReg}, {groupIdx, groupReg, -1} };
        boolean wrappedGroup = false;
        boolean wrappedRate = false;
        for (int[] site : sites) {
            if (site[0] == -1) continue;
            boolean isRate = site[2] >= 0;
            BuilderInstruction call;
            if (isRate) {
                call = (site[1] < 16 && site[2] < 16)
                    ? new BuilderInstruction35c(Opcode.INVOKE_STATIC, 2, site[1], site[2], 0, 0, 0, rateRef)
                    : new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, site[1], 2, rateRef);
            } else {
                call = site[1] < 16
                    ? new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, site[1], 0, 0, 0, 0, groupRef)
                    : new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, site[1], 1, groupRef);
            }
            mut.addInstruction(site[0] + 1, call);
            mut.addInstruction(site[0] + 2, new BuilderInstruction11x(Opcode.MOVE_RESULT, site[1]));
            if (isRate) wrappedRate = true;
            else wrappedGroup = true;
            System.out.println("    -> [PASS] Wrapped " + (isRate ? "isAlertRateLimited" : "suppressAlertingDueToGrouping")
                + " result (v" + site[1] + ") with FcmWakeFilter");
        }
        if (noteOut != null && noteOut.length > 0) {
            if (wrappedGroup && wrappedRate) {
                noteOut[0] = "Group Alert & Rate-Limit Filters";
            } else if (wrappedGroup) {
                noteOut[0] = "Group Alert Filter";
            } else {
                noteOut[0] = "Rate-Limit Filter";
            }
        }
        return new ImmutableMethod(
            m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
            m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
    }
}
