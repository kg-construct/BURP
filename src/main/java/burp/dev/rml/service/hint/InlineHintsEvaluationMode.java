package burp.dev.rml.service.hint;

import com.google.gson.annotations.SerializedName;
import org.jspecify.annotations.NullMarked;

/// Evaluation strategy for editor inline hints.
@NullMarked
public enum InlineHintsEvaluationMode {
    // TODO(0.0.6): remove legacy "independentEvaluation" alternate alias
    @SerializedName(value = "independent", alternate = {"independentEvaluation"})
    INDEPENDENT,

    // TODO(0.0.6): remove legacy "trace" alternate alias
    @SerializedName(value = "coherent", alternate = {"trace"})
    COHERENT
}
