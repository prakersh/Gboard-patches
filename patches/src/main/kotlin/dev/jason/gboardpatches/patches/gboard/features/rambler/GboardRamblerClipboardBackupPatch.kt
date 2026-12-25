package dev.jason.gboardpatches.patches.gboard.features.rambler

import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import dev.jason.gboardpatches.patches.gboard.shared.findMutableMethodOrThrow
import dev.jason.gboardpatches.patches.gboard.shared.gboardPatchesExtensionCarrierPatch
import dev.jason.gboardpatches.patches.gboard.shared.generated.GboardVersionBindings
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeCallEmitter
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeCallId
import dev.jason.gboardpatches.patches.shared.Constants.COMPATIBILITY_GBOARD

/**
 * Copies each Rambler dictation result into Gboard's clipboard history.
 *
 * Gboard builds its final text-to-commit result in the three-string holder constructed inside
 * AgenticDictationExtension. The constructor receives textToCommit and targetText; the runtime
 * records the transcript with a one-hour expiry so only those clipboard rows age out early.
 */
internal val gboardRamblerClipboardBackupPatch = bytecodePatch(
    description = "將 Rambler 語音輸入結果自動加入剪貼簿，這些語音項目一小時後過期\n" +
        "Copy each Rambler dictation result to clipboard history with a one-hour expiry.",
) {
    compatibleWith(COMPATIBILITY_GBOARD)
    dependsOn(gboardPatchesExtensionCarrierPatch)

    execute {
        check(GboardVersionBindings.targetVersion == "18.8.3")
        val resultConstructor = findMutableMethodOrThrow(
            classType = "Lfiw;",
            name = "<init>",
            returnType = "V",
            parameterTypes = listOf("Ljava/lang/String;", "Ljava/lang/String;", "Lxsb;"),
        )
        check(resultConstructor.implementation != null) { "Rambler result holder has no code" }
        // p1 = textToCommit, p2 = targetText; the new holder is p0 and not read yet.
        resultConstructor.addInstructions(
            0,
            RuntimeCallEmitter.invoke(
                RuntimeCallId.RAMBLER_CLIPBOARD_BACKUP_RUNTIME_ON_RESULT, "p1, p2"),
        )
    }
}
