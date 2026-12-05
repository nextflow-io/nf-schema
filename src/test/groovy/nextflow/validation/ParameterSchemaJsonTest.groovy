package nextflow.validation

import java.nio.file.Path
import nextflow.Session
import nextflow.validation.config.ValidationConfig
import nextflow.validation.exceptions.SchemaValidationException
import nextflow.validation.parameters.ParameterValidator
import spock.lang.Specification
import spock.lang.TempDir

class ParameterSchemaJsonTest extends Specification {

    @TempDir
    Path root

    void 'rejects trailing content in a parameter schema'() {
        given:
        Path path = root.resolve('nextflow_schema.json')
        path.text = '{"$schema":"https://json-schema.org/draft/2020-12/schema"}}'
        Session session = new Session([:])
        session.baseDir = root
        ParameterValidator validator = new ParameterValidator(new ValidationConfig([:], session))

        when:
        validator.validateParametersMap([parameters_schema: path.toString(), cast_cli_params: false], session)

        then:
        SchemaValidationException error = thrown(SchemaValidationException)
        error.message.contains("Invalid JSON in schema '${path.normalize()}'")
    }
}
