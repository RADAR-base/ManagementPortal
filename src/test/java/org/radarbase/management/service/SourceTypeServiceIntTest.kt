package org.radarbase.management.service

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.radarbase.management.ManagementPortalTestApp
import org.radarbase.management.repository.SourceDataRepository
import org.radarbase.management.repository.SourceTypeRepository
import org.radarbase.management.service.catalog.CatalogSourceType
import org.radarbase.management.service.mapper.CatalogSourceTypeMapper
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.junit.jupiter.SpringExtension
import org.springframework.transaction.annotation.Transactional

/**
 * Tests the import of source-types and source data from the catalogue server.
 *
 * @see SourceTypeService.saveSourceTypesFromCatalogServer
 */
@ExtendWith(SpringExtension::class)
@SpringBootTest(classes = [ManagementPortalTestApp::class])
@Transactional
internal class SourceTypeServiceIntTest(
    @Autowired private val sourceTypeService: SourceTypeService,
    @Autowired private val sourceTypeRepository: SourceTypeRepository,
    @Autowired private val sourceDataRepository: SourceDataRepository,
    @Autowired private val catalogSourceTypeMapper: CatalogSourceTypeMapper,
    @Autowired private val objectMapper: ObjectMapper,
) {
    @Test
    fun importsNewSourceTypeWithItsSourceData() {
        sourceTypeService.saveSourceTypesFromCatalogServer(
            listOf(catalogSourceType("1.0.0", "STEPS", "HEART_RATE"))
        )

        assertThat(sourceTypeRepository.findAll().filter { it.producer == PRODUCER }).hasSize(1)
        assertThat(sourceDataNames("1.0.0")).containsExactlyInAnyOrder(
            "${PRODUCER}_${MODEL}_1.0.0_STEPS",
            "${PRODUCER}_${MODEL}_1.0.0_HEART_RATE",
        )
    }

    @Test
    fun addsMissingSourceDataToExistingSourceType() {
        // An earlier import created the source-type, but none of its source data.
        val existing = catalogSourceTypeMapper
            .catalogSourceTypeToSourceType(catalogSourceType("1.0.0", "STEPS", "HEART_RATE"))!!
        sourceTypeRepository.saveAndFlush(existing)
        assertThat(sourceDataNames("1.0.0")).isEmpty()

        sourceTypeService.saveSourceTypesFromCatalogServer(
            listOf(catalogSourceType("1.0.0", "STEPS", "HEART_RATE"))
        )

        assertThat(sourceTypeRepository.findAll().filter { it.producer == PRODUCER }).hasSize(1)
        assertThat(sourceDataNames("1.0.0")).containsExactlyInAnyOrder(
            "${PRODUCER}_${MODEL}_1.0.0_STEPS",
            "${PRODUCER}_${MODEL}_1.0.0_HEART_RATE",
        )
    }

    @Test
    fun onlyAddsSourceDataThatIsMissing() {
        sourceTypeService.saveSourceTypesFromCatalogServer(
            listOf(catalogSourceType("1.0.0", "STEPS"))
        )
        val stepsId = sourceDataRepository
            .findOneBySourceDataName("${PRODUCER}_${MODEL}_1.0.0_STEPS")!!.id

        sourceTypeService.saveSourceTypesFromCatalogServer(
            listOf(catalogSourceType("1.0.0", "STEPS", "HEART_RATE"))
        )

        assertThat(sourceDataNames("1.0.0")).containsExactlyInAnyOrder(
            "${PRODUCER}_${MODEL}_1.0.0_STEPS",
            "${PRODUCER}_${MODEL}_1.0.0_HEART_RATE",
        )
        // The existing source data is kept, not replaced.
        assertThat(
            sourceDataRepository.findOneBySourceDataName("${PRODUCER}_${MODEL}_1.0.0_STEPS")!!.id
        ).isEqualTo(stepsId)
    }

    @Test
    fun importIsIdempotentAndHandlesDuplicateCatalogueEntries() {
        // The catalogue can list the same source-type twice, e.g. in two source-type groups,
        // and a source-type can list the same data type twice.
        val catalogue = listOf(
            catalogSourceType("1.0.0", "STEPS", "STEPS"),
            catalogSourceType("1.0.0", "STEPS", "HEART_RATE"),
        )

        sourceTypeService.saveSourceTypesFromCatalogServer(catalogue)
        sourceTypeService.saveSourceTypesFromCatalogServer(catalogue)

        assertThat(sourceTypeRepository.findAll().filter { it.producer == PRODUCER }).hasSize(1)
        assertThat(sourceDataNames("1.0.0")).containsExactlyInAnyOrder(
            "${PRODUCER}_${MODEL}_1.0.0_STEPS",
            "${PRODUCER}_${MODEL}_1.0.0_HEART_RATE",
        )
    }

    @Test
    fun skipsInvalidSourceDataWithoutFailingTheImport() {
        sourceTypeService.saveSourceTypesFromCatalogServer(
            listOf(
                catalogSourceType("1.0.0", null, "HEART/RATE", "STEPS"),
                catalogSourceType("2.0.0", "HEART_RATE"),
            )
        )

        assertThat(sourceDataNames("1.0.0")).containsExactly("${PRODUCER}_${MODEL}_1.0.0_STEPS")
        assertThat(sourceDataNames("2.0.0"))
            .containsExactly("${PRODUCER}_${MODEL}_2.0.0_HEART_RATE")
    }

    private fun sourceDataNames(version: String): List<String?> = sourceDataRepository.findAll()
        .filter {
            it.sourceType?.producer == PRODUCER &&
                    it.sourceType?.model == MODEL &&
                    it.sourceType?.catalogVersion == version
        }
        .map { it.sourceDataName }

    /** Catalogue source-type in the format the catalogue server returns. */
    private fun catalogSourceType(version: String, vararg types: String?): CatalogSourceType {
        val data = types.mapIndexed { i, type ->
            mapOf(
                "topic" to "test_topic_$i",
                "type" to type,
                "unit" to "NON_DIMENSIONAL",
                "key_schema" to "org.radarcns.kafka.ObservationKey",
                "value_schema" to "org.radarcns.passive.test.Value$i",
                "sample_rate" to mapOf("dynamic" to true, "configurable" to false),
            )
        }
        val json = objectMapper.writeValueAsString(
            mapOf(
                "name" to "${PRODUCER}_$MODEL",
                "doc" to "Test source-type",
                "vendor" to PRODUCER,
                "model" to MODEL,
                "version" to version,
                "scope" to "PASSIVE",
                "data" to data,
            )
        )
        return objectMapper.readValue(json, CatalogSourceType::class.java)
    }

    companion object {
        private const val PRODUCER = "TestCatalogVendor"
        private const val MODEL = "TestModel"
    }
}
