package com.pocketnode.server.engine

/** The installed models. In stage 2 the Android app provides a variant that reads the model directory. */
interface ModelCatalog {
    fun list(): List<ModelFile>
    fun find(id: String): ModelFile?
}

class InMemoryModelCatalog(private val models: List<ModelFile>) : ModelCatalog {
    override fun list(): List<ModelFile> = models
    override fun find(id: String): ModelFile? = models.firstOrNull { it.id == id }
}
