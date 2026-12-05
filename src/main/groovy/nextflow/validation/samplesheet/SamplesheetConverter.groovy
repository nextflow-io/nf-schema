package nextflow.validation.samplesheet

import static nextflow.validation.utils.Colors.getLogColors
import static nextflow.validation.utils.FilesHelper.fileToJson
import static nextflow.validation.utils.FilesHelper.fileToObject
import static nextflow.validation.utils.FilesHelper.getFileHeader
import static nextflow.validation.utils.Common.findDeep
import static nextflow.validation.utils.Common.hasDeepKey

import groovy.json.JsonSlurper
import groovy.util.logging.Slf4j
import groovy.transform.CompileStatic
import java.nio.file.Path

import org.json.JSONArray
import org.json.JSONObject

import nextflow.Nextflow

import nextflow.validation.config.ValidationConfig
import nextflow.validation.exceptions.SchemaValidationException
import nextflow.validation.logging.ValidationLogger
import nextflow.validation.validators.JsonSchemaValidator
import nextflow.validation.validators.ValidationResult
import nextflow.validation.utils.GroovyVariables

/**
 * @author : mirpedrol <mirp.julia@gmail.com>
 * @author : nvnieuwk <nicolas.vannieuwkerke@ugent.be>
 * @author : awgymer
 */

@Slf4j
@CompileStatic
class SamplesheetConverter {

    final private ValidationConfig config

    SamplesheetConverter(ValidationConfig configInput) {
        config = configInput
    }

    final private Set<String> unrecognisedHeaders = []
    private List<Map> rows = []
    private Map meta = [:]

    private Binding paramsBinding

    /*
    Convert the samplesheet to a list of entries based on a schema
    */
    List validateAndConvertToList(
        Path samplesheetFile,
        Path schemaFile,
        Map params,
        ValidationLogger unrecognisedHeadersLogger
    ) {

        Map colors = getLogColors(config.monochromeLogs)

        String schemaName = schemaFile.toUriString()
        String samplesheetName = samplesheetFile.toUriString()

        // Some checks before validating
        if (!schemaFile.exists()) {
            String msg = "${colors.red}JSON schema file ${schemaName} does not exist\n${colors.reset}\n"
            throw new SchemaValidationException(msg)
        }

        // JsonSlurper retains the order specified in the JSON schema. This is important for the samplesheet conversion.
        Map schemaMap = new JsonSlurper().parseText(schemaFile.text) as Map
        List<String> schemaKeys = schemaMap.keySet() as List<String>
        if (schemaKeys.contains('properties') || !schemaKeys.contains('items')) {
            /* groovylint-disable-next-line LineLength */
            String msg = "${colors.red}The schema for '${samplesheetName}' (${schemaName}) is not valid. Please make sure that 'items' is the top level keyword and not 'properties'\n${colors.reset}\n"
            throw new SchemaValidationException(msg)
        }

        if (!samplesheetFile.exists()) {
            String msg = "${colors.red}Samplesheet file ${samplesheetName} does not exist\n${colors.reset}\n"
            throw new SchemaValidationException(msg)
        }

        // Validate
        JsonSchemaValidator validator = new JsonSchemaValidator(config)
        JSONObject schemaJson = new JSONObject(schemaFile.text)
        List samplesheetList
        List samplesheetListTemp = fileToObject(samplesheetFile, schemaJson) as List
        if (config.allowParamsSubstitution) {
            paramsBinding = new Binding([params: params])
            samplesheetList = substituteParameters(samplesheetListTemp) as List
        } else {
            samplesheetList = samplesheetListTemp
        }
        JSONArray samplesheet = fileToJson(samplesheetList) as JSONArray
        ValidationResult validationResult = validator.validate(samplesheet, schemaJson, schemaFile)
        List<String> validationErrors = validationResult.getErrors('field')
        if (validationErrors) {
            /* groovylint-disable-next-line LineLength */
            String msg = "${colors.red}The following errors have been detected in ${samplesheetName}:\n\n" + validationErrors.join('\n').trim() + "\n${colors.reset}\n"
            List requiredHeaders = (schemaMap['items'] as Map)?.get('required') as List
            msg += delimiterHint(samplesheetFile, requiredHeaders)
            log.error('Validation of samplesheet failed!')
            throw new SchemaValidationException(msg, validationErrors)
        }

        rows = []

        List channelFormat = samplesheetList.collect { entry ->
            resetMeta()
            Object result = formatEntry(entry, schemaMap['items'] as Map)
            if (isMeta()) {
                if (result in List) {
                    ((List) result).add(0, meta)
                } else {
                    result = [meta, result]
                }
            }
            return result
        }

        logUnrecognisedHeaders(samplesheetName, unrecognisedHeadersLogger)

        return channelFormat
    }

    private static String delimiterHint(Path file, List requiredHeaders) {
        String extension = file.extension
        if (!(extension in ['csv', 'tsv']) || (requiredHeaders?.size() ?: 0) < 2) {
            return ''
        }

        String expected = extension == 'csv' ? ',' : '\t'
        String alternate = extension == 'csv' ? '\t' : ','
        String header = getFileHeader(file)
        if (!header || header.contains(expected) || header.contains('"')) {
            return ''
        }

        List<String> fields = header.split(alternate).collect { field -> field.trim() }
        if (!fields.containsAll(requiredHeaders)) {
            return ''
        }

        String separator = extension == 'csv' ? 'comma' : 'tab'
        return "\nA .${extension} samplesheet uses ${separator}-separated fields. Check the delimiter.\n"
    }

    // Substitute parameters in the input object recursively using the paramsBinding
    private Object substituteParameters(Object input) {
        if (input in List) {
            return input.collect { entry -> substituteParameters(entry) }
        }
        if (input in Map) {
            return (input as Map).collectEntries { key, value -> [key, substituteParameters(value)] }
        }
        if (input in String) {
            return GroovyVariables.evaluate(input as String, paramsBinding)
        }
        return input
    }

    private void resetMeta() {
        meta = [:]
    }

    private Boolean isMeta() {
        return meta.size() > 0
    }

    private void addUnrecognisedHeader(String header) {
        unrecognisedHeaders.add(header)
    }

    private void logUnrecognisedHeaders(String fileName, ValidationLogger logger) {
        if (unrecognisedHeaders.size() > 0) {
            String processedHeaders = unrecognisedHeaders.collect { header -> "\t- ${header}" }.join('\n')
            String msg = "Found the following unidentified headers in ${fileName}:\n${processedHeaders}\n" as String
            logger.log(msg)
        }
    }

    /*
    This function processes an input value based on a schema.
    The output will be created for addition to the output channel.
    */
    private Object formatEntry(Object inputObject, Map schema, String headerPrefix = '') {
        // Add default values for missing entries
        Object input = inputObject != null ?
            inputObject :
            hasDeepKey(schema, 'default') ?
                findDeep(schema, 'default') :
                []

        if (input in Map) {
            Map inputMap = (Map) input
            List result = []
            Map properties = findDeep(schema, 'properties') as Map
            Set unusedKeys = inputMap.keySet() - properties.keySet()

            // Check for properties in the samplesheet that have not been defined in the schema
            unusedKeys.each { key -> addUnrecognisedHeader("${headerPrefix}${key}" as String) }

            // Loop over every property to maintain the correct order
            properties.each { property, schemaValues ->
                Object value = inputMap[property]
                Map schemaValuesMap = schemaValues as Map
                List metaIds = schemaValuesMap['meta'] in List ?
                    schemaValuesMap['meta'] as List :
                    schemaValuesMap['meta'] in String ?
                        [schemaValuesMap['meta']] :
                        []
                String prefix = headerPrefix ? "${headerPrefix}${property}." : "${property}."

                // Add the value to the meta map if needed
                if (metaIds) {
                    metaIds.each { id ->
                        meta["${id}"] = processMeta(value, schemaValuesMap, prefix)
                    }
                }
                // return the correctly casted value
                else {
                    result.add(formatEntry(value, schemaValuesMap, prefix))
                }
            }
            return result
        } else if (input in List) {
            List result = []
            Integer count = 0
            ((List) input).each { entry ->
                // return the correctly casted value
                String prefix = headerPrefix ? "${headerPrefix}${count}." : "${count}."
                result.add(formatEntry(entry, findDeep(schema, 'items') as Map, prefix))
                count++
            }
            return result
        }
        // Cast value to path type if needed and return the value
        return processValue(input, schema)
    }

    final private List validPathFormats = ['file-path', 'path', 'directory-path', 'file-path-pattern']
    final private List schemaOptions = ['anyOf', 'oneOf', 'allOf']

    /*
    This function processes a value that's not a map or list and casts it to a file type if necessary.
    When there is uncertainty if the value should be a path, some simple logic is applied that tries
    to guess if it should be a file type
    */
    private Object processValue(Object value, Map schemaEntry) {
        if (!(value in String) || schemaEntry == null) {
            return value
        }
        String stringValue = (String) value

        String defaultFormat = schemaEntry.format ?: ''

        // A valid path format has been found in the schema
        Boolean foundStringFileFormat = false

        // Type string has been found without a valid path format
        Boolean foundStringNoFileFormat = false

        if ((schemaEntry.type ?: '') == 'string') {
            if (validPathFormats.contains(schemaEntry.format ?: defaultFormat)) {
                foundStringFileFormat = true
            } else {
                foundStringNoFileFormat = true
            }
        }

        schemaOptions.each { option ->
            schemaEntry[option]?.each { subSchema ->
                if ((subSchema['type'] ?: '' ) == 'string') {
                    if (validPathFormats.contains(subSchema['format'] ?: defaultFormat)) {
                        foundStringFileFormat = true
                    } else {
                        foundStringNoFileFormat = true
                    }
                }
            }
        }

        if (foundStringFileFormat && !foundStringNoFileFormat) {
            return Nextflow.file(stringValue)
        } else if (foundStringFileFormat && foundStringNoFileFormat) {
            // Do a simple check if the object could be a path
            // This check looks for / in the filename or if a dot is
            // present in the last 7 characters (possibly indicating an extension)
            if (
                stringValue.contains('/') ||
                (stringValue.size() >= 7 && stringValue[-7..-1].contains('.')) ||
                (stringValue.size() < 7 && stringValue.contains('.'))
            ) {
                return Nextflow.file(stringValue)
            }
        }
        return value
    }

    /*
    This function processes an input value based on a schema.
    The output will be created for addition to the meta map.
    */
    private Object processMeta(Object inputObject, Map schema, String headerPrefix) {
        // Add default values for missing entries
        Object input = inputObject != null ?
            inputObject :
            hasDeepKey(schema, 'default') ?
                findDeep(schema, 'default') :
                []

        if (input in Map) {
            Map inputMap = (Map) input
            Map result = [:]
            Map properties = findDeep(schema, 'properties') as Map
            Set unusedKeys = inputMap.keySet() - properties.keySet()
            // Check for properties in the samplesheet that have not been defined in the schema
            unusedKeys.each { key -> addUnrecognisedHeader("${headerPrefix}${key}" as String) }

            // Loop over every property to maintain the correct order
            properties.each { property, schemaValues ->
                Object value = inputMap[property]
                String prefix = headerPrefix ? "${headerPrefix}${property}." : "${property}."
                result[property] = processMeta(value, schemaValues as Map, prefix)
            }
            return result
        } else if (input in List) {
            List result = []
            Integer count = 0
            ((List) input).each { entry ->
                // return the correctly casted value
                String prefix = headerPrefix ? "${headerPrefix}${count}." : "${count}."
                result.add(processMeta(entry, findDeep(schema, 'items') as Map, prefix))
                count++
            }
            return result
        }
        // Cast value to path type if needed and return the value
        return processValue(input, schema)
    }

}
