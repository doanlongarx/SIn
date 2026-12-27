package com.longapp.nf274slaser

import android.content.Context
import org.json.JSONObject
import java.io.File

class ProjectRepository(context: Context) {
    private val dir = File(context.filesDir, "projects").apply { mkdirs() }

    fun loadAll(): List<FloorPlanProject> {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: emptyArray()
        val list = files.mapNotNull { f ->
            try {
                FloorPlanProject.fromJson(JSONObject(f.readText(Charsets.UTF_8)))
            } catch (_: Exception) {
                null
            }
        }.sortedByDescending { it.updatedAt }
        return if (list.isEmpty()) {
            val initial = FloorPlanProject(name = "Phòng khách 1", ceilingHeightMm = 3000)
            save(initial)
            listOf(initial)
        } else list
    }

    fun save(project: FloorPlanProject) {
        val f = File(dir, "${project.id}.json")
        f.writeText(project.toJson().toString(2), Charsets.UTF_8)
    }

    fun delete(projectId: String) {
        File(dir, "$projectId.json").delete()
    }
}
