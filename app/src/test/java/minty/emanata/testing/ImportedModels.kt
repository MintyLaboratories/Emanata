package minty.emanata.testing

import minty.emanata.ai.AiStep
import minty.emanata.ai.ModelImports
import minty.emanata.ai.ModelStore
import minty.emanata.ai.UserModel
import minty.emanata.ai.UserModels

/** An imported model [id] named [name] at [step], [pageMs] a page, its files staged and taken in as an import leaves them. */
fun ModelStore.imported(id: String, name: String, step: AiStep, pageMs: Long): UserModel {
    // The app's start tidies the store on the imports' thread: done before this writes it.
    ModelImports.settle()
    val files = userFiles(staging(id).apply { mkdirs() })
    files.param.writeText("7767517\n1 1\nInput in0 0 1 in0\n")
    files.bin.writeBytes(ByteArray(100))
    val m = UserModel(id, name, step, if (step == AiStep.UPSCALE) 2 else 1, pageMs, files.param.length(), 100, "a".repeat(64), "b".repeat(64))
    saveUser(m)
    UserModels.load(this)
    return m
}

/** Deletes every imported model in this store and reads them again: none left for the next test. */
fun ModelStore.dropImported() {
    for (m in userModels()) delete(m)
    UserModels.load(this)
}
