package app.quiz.recommendation;

import app.quiz.recommendation.PracticeRecommendation.NumericalFailure;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.apache.commons.math3.linear.Array2DRowRealMatrix;
import org.apache.commons.math3.linear.ArrayRealVector;
import org.apache.commons.math3.linear.CholeskyDecomposition;
import org.apache.commons.math3.linear.DecompositionSolver;
import org.apache.commons.math3.linear.NonPositiveDefiniteMatrixException;

final class LinUcbMath {
    static final int DIMENSIONS = 7;
    private static final double MIN_PIVOT = 1e-12;
    private static final double MIN_EXPLORATION_QUADRATIC = -1e-12;

    private LinUcbMath() {}

    static double[][] identity() {
        var result = new double[DIMENSIONS][DIMENSIONS];
        for (int i = 0; i < DIMENSIONS; i++) {
            result[i][i] = 1;
        }
        return result;
    }

    static double[] vector(JsonNode value) {
        requireArray(value);
        var result = new double[DIMENSIONS];
        for (int i = 0; i < DIMENSIONS; i++) {
            JsonNode element = value.get(i);
            if (!element.isNumber()) throw new NumericalFailure("Non-numeric vector element");
            result[i] = finite(element.doubleValue());
        }
        return result;
    }

    static double[][] matrix(JsonNode value) {
        requireArray(value);
        var result = new double[DIMENSIONS][];
        for (int i = 0; i < DIMENSIONS; i++) {
            result[i] = vector(value.get(i));
        }
        return result;
    }

    private static void requireArray(JsonNode value) {
        if (value == null || !value.isArray() || value.size() != DIMENSIONS) {
            throw new NumericalFailure("Incorrect model or context dimensions");
        }
    }

    static DecompositionSolver factor(double[][] matrix) {
        for (int row = 0; row < DIMENSIONS; row++) {
            for (int col = 0; col < row; col++) {
                if (matrix[row][col] != matrix[col][row]) {
                    throw new NumericalFailure("Model matrix is not symmetric");
                }
            }
        }
        try {
            var cholesky = new CholeskyDecomposition(new Array2DRowRealMatrix(matrix), 0, MIN_PIVOT);
            var factor = cholesky.getLT();
            for (int i = 0; i < DIMENSIONS; i++) {
                if (finite(factor.getEntry(i, i)) <= 0) throw new NumericalFailure("Invalid Cholesky factor");
            }
            return cholesky.getSolver();
        } catch (NonPositiveDefiniteMatrixException invalid) {
            throw new NumericalFailure("Non-positive or near-singular model", invalid);
        }
    }

    static double score(DecompositionSolver solver, double[] b, double[] features) {
        var x = new ArrayRealVector(features);
        var theta = solver.solve(new ArrayRealVector(b));
        double mean = finite(x.dotProduct(theta));
        double quadratic = finite(x.dotProduct(solver.solve(x)));
        if (quadratic < MIN_EXPLORATION_QUADRATIC) throw new NumericalFailure("Negative exploration quadratic");
        return finite(mean + Math.sqrt(Math.max(0, quadratic)));
    }

    static double finite(double value) {
        if (!Double.isFinite(value)) throw new NumericalFailure("Non-finite numerical result");
        return value;
    }

    static ArrayNode array(double[] values) {
        var array = JsonNodeFactory.instance.arrayNode();
        for (double value : values) {
            array.add(value);
        }
        return array;
    }
}
