package nextflow.validation

import dev.harrel.jsonschema.ValidatorFactory
import dev.harrel.jsonschema.providers.OrgJsonNode
import nextflow.validation.config.ValidationConfig
import nextflow.validation.validators.ValidationResult
import org.json.JSONObject
import spock.lang.Specification

class ConditionalValidationResultTest extends Specification {

    void 'report specific conditional errors for each parameter'() {
        given:
        JSONObject schema = new JSONObject('''{
            "type": "object", "properties": {
                "rows": {"type": "array", "items": {
                    "if": {"properties": {"flag": {"const": true}}},
                    "then": {"required": ["baz"]},
                    "else": {"required": ["quux"]}
                }}
            }
        }''')
        JSONObject invalid = new JSONObject('{"rows":[{"flag":true},{"flag":false}]}')
        JSONObject valid = new JSONObject('{"rows":[{"flag":true,"baz":1},{"flag":false,"quux":2}]}')
        def validator = new ValidatorFactory().withJsonNodeFactory(new OrgJsonNode.Factory())

        when:
        def invalidResult = new ValidationResult(validator.validate(schema, invalid), invalid, schema, new ValidationConfig())
        def validResult = new ValidationResult(validator.validate(schema, valid), valid, schema, new ValidationConfig())

        then:
        def messages = invalidResult.getErrors('parameter')
        messages.any { it.contains('--rows.0') && it.contains('Missing required parameter(s): baz') }
        messages.any { it.contains('--rows.1') && it.contains('Missing required parameter(s): quux') }
        messages.every { !it.contains("does not match against schema from") }
        validResult.getErrors('parameter').isEmpty()
    }
}
