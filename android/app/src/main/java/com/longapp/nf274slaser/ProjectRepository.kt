package com.longapp.nf274slaser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class WorkspaceSnapshot(
    val projects: List<SurveyProject>,
    val drawings: List<FloorPlanProject>,
    val deletedProjects: Map<String, Long> = emptyMap(),
    val deletedDrawings: Map<String, Long> = emptyMap()
)

class ProjectRepository(context: Context) {
    private val dir = File(context.filesDir, "projects").apply { mkdirs() }
    private val indexFile = File(dir, "_projects_index.json")

    fun loadWorkspace(): WorkspaceSnapshot {
        val projectsMap = LinkedHashMap<String, SurveyProject>()
        val deletedProjects = LinkedHashMap<String, Long>()
        val deletedDrawings = LinkedHashMap<String, Long>()

        if (indexFile.isFile) {
            try {
                val root = JSONObject(indexFile.readText(Charsets.UTF_8))
                val pArr = root.optJSONArray("projects")
                if (pArr != null) {
                    for (i in 0 until pArr.length()) {
                        val sp = SurveyProject.fromJson(pArr.getJSONObject(i))
                        projectsMap[sp.id] = sp
                    }
                }
                root.optJSONObject("deletedProjects")?.let { obj ->
                    obj.keys().forEach { k -> deletedProjects[k] = obj.optLong(k, 0L) }
                }
                root.optJSONObject("deletedDrawings")?.let { obj ->
                    obj.keys().forEach { k -> deletedDrawings[k] = obj.optLong(k, 0L) }
                }
            } catch (_: Exception) {}
        }

        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") && f.name != "_projects_index.json" } ?: emptyArray()
        val drawings = files.mapNotNull { f ->
            try {
                FloorPlanProject.fromJson(JSONObject(f.readText(Charsets.UTF_8)))
            } catch (_: Exception) {
                null
            }
        }.sortedByDescending { it.updatedAt }.toMutableList()

        // Ensure every drawing's parent SurveyProject exists (migrates legacy drawings seamlessly)
        for (d in drawings) {
            if (!projectsMap.containsKey(d.projectId)) {
                projectsMap[d.projectId] = SurveyProject(
                    id = d.projectId,
                    name = d.projectName.ifBlank { DEFAULT_SURVEY_PROJECT_NAME },
                    locked = false,
                    createdAt = d.updatedAt,
                    updatedAt = d.updatedAt
                )
            }
        }

        if (projectsMap.isEmpty()) {
            val defProj = SurveyProject(id = DEFAULT_SURVEY_PROJECT_ID, name = DEFAULT_SURVEY_PROJECT_NAME)
            projectsMap[defProj.id] = defProj
        }

        val firstProj = projectsMap.values.first()
        if (drawings.isEmpty()) {
            val initial = FloorPlanProject(
                projectId = firstProj.id,
                projectName = firstProj.name,
                name = "Phòng khách 1",
                ceilingHeightMm = 3000
            )
            save(initial, firstProj.locked)
            drawings.add(initial)
        }

        // Normalize projectName on drawings to match parent project
        val normalizedDrawings = drawings.map { d ->
            val pName = projectsMap[d.projectId]?.name ?: d.projectName
            if (pName != d.projectName) d.copy(projectName = pName) else d
        }
        val sortedProjects = projectsMap.values.sortedByDescending { it.updatedAt }
        saveIndex(sortedProjects, deletedProjects, deletedDrawings)
        return WorkspaceSnapshot(sortedProjects, normalizedDrawings, deletedProjects, deletedDrawings)
    }

    fun loadAll(): List<FloorPlanProject> = loadWorkspace().drawings

    fun save(drawing: FloorPlanProject, projectLocked: Boolean = false) {
        val f = File(dir, "${drawing.id}.json")
        f.writeText(drawing.toJson(projectLocked).toString(2), Charsets.UTF_8)
    }

    fun delete(drawingId: String) {
        File(dir, "$drawingId.json").delete()
    }

    fun saveIndex(
        projects: List<SurveyProject>,
        deletedProjects: Map<String, Long>,
        deletedDrawings: Map<String, Long>
    ) {
        val root = JSONObject().apply {
            put("version", 2)
            put("projects", JSONArray().apply { projects.forEach { put(it.toJson()) } })
            put("deletedProjects", JSONObject().apply { deletedProjects.forEach { (k, v) -> put(k, v) } })
            put("deletedDrawings", JSONObject().apply { deletedDrawings.forEach { (k, v) -> put(k, v) } })
            put("updatedAt", System.currentTimeMillis())
        }
        indexFile.writeText(root.toString(2), Charsets.UTF_8)
    }

    fun replaceWorkspace(snapshot: WorkspaceSnapshot) {
        val validIds = snapshot.drawings.map { it.id }.toHashSet()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") && f.name != "_projects_index.json" } ?: emptyArray()
        for (f in files) {
            val id = f.name.removeSuffix(".json")
            if (!validIds.contains(id)) f.delete()
        }
        val lockMap = snapshot.projects.associate { it.id to it.locked }
        for (d in snapshot.drawings) {
            save(d, lockMap[d.projectId] == true)
        }
        saveIndex(snapshot.projects, snapshot.deletedProjects, snapshot.deletedDrawings)
    }
}
