package dev.afina.core.skills

import dev.afina.core.model.Skill
import dev.afina.core.model.SkillMetadata

class SkillDeniedException(val reason: String) : RuntimeException("permission denied: $reason")
class SkillValidationException(message: String) : RuntimeException(message)

class SkillRegistry {
    private val skills = linkedMapOf<String, Skill>()
    @Volatile private var moduleSkills: Map<String, Skill> = emptyMap()

    fun register(skill: Skill): SkillRegistry {
        require(skills.putIfAbsent(skill.metadata.id, skill) == null) {
            "skill already registered: ${skill.metadata.id}"
        }
        return this
    }

    fun replaceModuleSkills(updated: List<Skill>) {
        moduleSkills = updated.associateBy { it.metadata.id }
    }

    fun get(id: String): Skill? = skills[id] ?: moduleSkills[id]
    fun list(): List<SkillMetadata> = (skills + moduleSkills).values.map { it.metadata }
    fun ids(): Set<String> = skills.keys + moduleSkills.keys
}
