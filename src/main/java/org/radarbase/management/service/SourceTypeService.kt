package org.radarbase.management.service

import org.radarbase.management.domain.SourceType
import org.radarbase.management.repository.SourceDataRepository
import org.radarbase.management.repository.SourceTypeRepository
import org.radarbase.management.security.Constants
import org.radarbase.management.service.catalog.CatalogSourceData
import org.radarbase.management.service.catalog.CatalogSourceType
import org.radarbase.management.service.dto.ProjectDTO
import org.radarbase.management.service.dto.SourceTypeDTO
import org.radarbase.management.service.mapper.CatalogSourceDataMapper
import org.radarbase.management.service.mapper.CatalogSourceTypeMapper
import org.radarbase.management.service.mapper.ProjectMapper
import org.radarbase.management.service.mapper.SourceTypeMapper
import org.radarbase.management.web.rest.errors.EntityName
import org.radarbase.management.web.rest.errors.ErrorConstants
import org.radarbase.management.web.rest.errors.NotFoundException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.*
import javax.validation.constraints.NotNull

/**
 * Service Implementation for managing SourceType.
 */
@Service
@Transactional
class SourceTypeService(
    @Autowired private val sourceTypeRepository: SourceTypeRepository,
    @Autowired private val sourceTypeMapper: SourceTypeMapper,
    @Autowired private val sourceDataRepository: SourceDataRepository,
    @Autowired private val catalogSourceTypeMapper: CatalogSourceTypeMapper,
    @Autowired private val catalogSourceDataMapper: CatalogSourceDataMapper,
    @Autowired private val projectMapper: ProjectMapper
) {

    /**
     * Save a sourceType.
     *
     * @param sourceTypeDto the entity to save
     * @return the persisted entity
     */
    fun save(sourceTypeDto: SourceTypeDTO): SourceTypeDTO {
        log.debug("Request to save SourceType : {}", sourceTypeDto)
        var sourceType = sourceTypeMapper.sourceTypeDTOToSourceType(sourceTypeDto)
        // populate the SourceType of our SourceData's
        for (data in sourceType.sourceData) {
            data.sourceType = sourceType
        }
        sourceType = sourceTypeRepository.save(sourceType)
        sourceDataRepository.saveAll(sourceType.sourceData)
        return sourceTypeMapper.sourceTypeToSourceTypeDTO(sourceType)
    }

    /**
     * Get all the sourceTypes.
     *
     * @return the list of entities
     */
    @Transactional(readOnly = true)
    fun findAll(): List<SourceTypeDTO> {
        log.debug("Request to get all SourceTypes")
        val result = sourceTypeRepository.findAllWithEagerRelationships()
        return result
            .map { sourceType: SourceType -> sourceTypeMapper.sourceTypeToSourceTypeDTO(sourceType) }
            .toList()
    }

    /**
     * Get all sourceTypes with pagination.
     *
     * @param pageable params
     * @return the list of entities
     */
    fun findAll(pageable: Pageable): Page<SourceTypeDTO> {
        log.debug("Request to get SourceTypes")
        return sourceTypeRepository.findAll(pageable)
            .map { sourceType: SourceType -> sourceTypeMapper.sourceTypeToSourceTypeDTO(sourceType) }
    }

    /**
     * Delete the  sourceType by id.
     *
     * @param id the id of the entity
     */
    fun delete(id: Long) {
        log.debug("Request to delete SourceType : {}", id)
        sourceTypeRepository.deleteById(id)
    }

    /**
     * Fetch SourceType by producer and model.
     */
    fun findByProducerAndModelAndVersion(
        @NotNull producer: String?,
        @NotNull model: String?, @NotNull version: String?
    ): SourceTypeDTO {
        log.debug(
            "Request to get SourceType by producer and model and version: {}, {}, {}",
            producer, model, version
        )
        if (producer == null || model == null || version == null) {
            throw NotFoundException(
                "SourceType not found with producer, model, " + "version ", EntityName.SOURCE_TYPE,
                ErrorConstants.ERR_SOURCE_TYPE_NOT_FOUND, Collections.singletonMap(
                    "producer-model-version",
                    "$producer-$model-$version"
                )
            )
        }
        val result =
            sourceTypeRepository.findOneWithEagerRelationshipsByProducerAndModelAndVersion(producer, model, version)
                ?: throw NotFoundException(
                    "SourceType not found with producer, model, " + "version ", EntityName.SOURCE_TYPE,
                    ErrorConstants.ERR_SOURCE_TYPE_NOT_FOUND, Collections.singletonMap(
                        "producer-model-version",
                        "$producer-$model-$version"
                    )
                )

        return sourceTypeMapper.sourceTypeToSourceTypeDTO(result)
    }

    /**
     * Fetch SourceType by producer.
     */
    fun findByProducer(producer: String): List<SourceTypeDTO> {
        log.debug("Request to get SourceType by producer: {}", producer)
        val sourceTypes = sourceTypeRepository
            .findWithEagerRelationshipsByProducer(producer)
        return sourceTypeMapper.sourceTypesToSourceTypeDTOs(
            sourceTypes
        )
    }

    /**
     * Fetch SourceType by producer and model.
     */
    fun findByProducerAndModel(producer: String, model: String): List<SourceTypeDTO> {
        log.debug("Request to get SourceType by producer and model: {}, {}", producer, model)
        val sourceTypes = sourceTypeRepository
            .findWithEagerRelationshipsByProducerAndModel(producer, model)
        return sourceTypeMapper.sourceTypesToSourceTypeDTOs(
            sourceTypes
        )
    }

    /**
     * Find projects associated to a particular SourceType.
     *
     * @param producer the SourceType producer
     * @param model the SourceType model
     * @param version the SourceType catalogVersion
     * @return the list of projects associated with this SourceType
     */
    fun findProjectsBySourceType(producer: String, model: String, version: String): List<ProjectDTO> {
        return projectMapper.projectsToProjectDTOs(
            sourceTypeRepository
                .findProjectsBySourceType(producer, model, version)
        )
    }

    /**
     * Converts given [CatalogSourceType] to [SourceType] and saves it to the database
     * after validations. Source-types that already exist are not changed, but any of their
     * catalogue source data that is missing from the database is added, so that source data
     * that failed to import earlier is filled in on the next import.
     * @param catalogSourceTypes list of source-type from catalogue-server.
     */
    @Transactional
    fun saveSourceTypesFromCatalogServer(catalogSourceTypes: List<CatalogSourceType>) {
        for (catalogSourceType in catalogSourceTypes) {
            val mappedSourceType = catalogSourceTypeMapper
                .catalogSourceTypeToSourceType(catalogSourceType)
            if (!isSourceTypeValid(mappedSourceType)) {
                continue
            }
            val sourceTypeKey = mappedSourceType!!.producer +
                    "_" + mappedSourceType.model +
                    "_" + mappedSourceType.catalogVersion

            try {
                val existingSourceType = sourceTypeRepository
                    .findOneWithEagerRelationshipsByProducerAndModelAndVersion(
                        mappedSourceType.producer!!,
                        mappedSourceType.model!!,
                        mappedSourceType.catalogVersion!!,
                    )
                val sourceType = if (existingSourceType != null) {
                    log.info(
                        "Source-type {} is already available, adding missing source data only",
                        sourceTypeKey,
                    )
                    existingSourceType
                } else {
                    sourceTypeRepository.save(mappedSourceType)
                }

                val added = saveMissingSourceData(sourceType, catalogSourceType.data.orEmpty())
                if (added > 0) {
                    log.info("Imported {} source data for source-type {}", added, sourceTypeKey)
                }
            } catch (ex: RuntimeException) {
                log.error("Failed to import source type {}", sourceTypeKey, ex)
            }
        }
        log.info("Completed source-type import from catalog-server")
    }

    /**
     * Saves the source data of [catalogSourceData] that is not yet in the database for
     * [sourceType]. Entries are checked against the database constraints before saving,
     * because a failed save would roll back the whole import transaction.
     * @return the number of source data saved.
     */
    private fun saveMissingSourceData(
        sourceType: SourceType,
        catalogSourceData: List<CatalogSourceData>,
    ): Int {
        var added = 0
        for (catalogData in catalogSourceData) {
            val sourceData = catalogSourceDataMapper
                .catalogSourceDataToSourceData(catalogData)
                ?: continue
            val sourceDataType = sourceData.sourceDataType
            if (sourceDataType.isNullOrBlank()) {
                log.warn(
                    "Catalog source data {} of source-type {} has no type. Skipping import.",
                    catalogData.topic, sourceType.name,
                )
                continue
            }
            // sourceDataName should be unique
            // generated by combining sourceDataType and source-type configs
            val sourceDataName = sourceType.producer +
                    "_" + sourceType.model +
                    "_" + sourceType.catalogVersion +
                    "_" + sourceDataType
            if (!ENTITY_ID_PATTERN.matches(sourceDataName)) {
                log.warn(
                    "Source data name {} contains unsupported characters. Skipping import.",
                    sourceDataName,
                )
                continue
            }
            // Also finds source data saved earlier in this import, because the query
            // flushes pending inserts first.
            if (sourceDataRepository.findOneBySourceDataName(sourceDataName) != null) {
                log.debug("Source data {} is already available", sourceDataName)
                continue
            }
            sourceData.sourceDataName(sourceDataName)
            sourceData.sourceType(sourceType)
            sourceDataRepository.save(sourceData)
            added++
        }
        return added
    }

    companion object {
        private val log = LoggerFactory.getLogger(SourceTypeService::class.java)
        private val ENTITY_ID_PATTERN = Regex(Constants.ENTITY_ID_REGEX)
        private fun isSourceTypeValid(sourceType: SourceType?): Boolean {
            if (sourceType!!.producer == null) {
                log.warn(
                    "Catalog source-type {} does not have a vendor. "
                            + "Skipping importing this type", sourceType.name
                )
                return false
            }
            if (sourceType.model == null) {
                log.warn(
                    "Catalog source-type {} does not have a model. "
                            + "Skipping importing this type", sourceType.name
                )
                return false
            }
            if (sourceType.catalogVersion == null) {
                log.warn(
                    "Catalog source-type {} does not have a version. "
                            + "Skipping importing this type", sourceType.name
                )
                return false
            }
            return true
        }
    }
}
