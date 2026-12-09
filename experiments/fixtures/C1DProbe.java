import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.Arrays;
import java.util.stream.Collectors;
import org.apache.commons.math3.linear.Array2DRowRealMatrix;
import org.apache.commons.math3.linear.ArrayRealVector;
import org.apache.commons.math3.linear.CholeskyDecomposition;
import org.apache.commons.math3.linear.NonPositiveDefiniteMatrixException;

// Standalone compatibility probe for C1-D. No application or JDBC dependencies are loaded.
class C1DProbe {
    public static void main(String[] args) throws Exception {
        try (var input = new BufferedReader(new InputStreamReader(System.in))) {
            for (String line; (line = input.readLine()) != null;) {
                double[] values = Arrays.stream(line.split(",")).mapToDouble(Double::parseDouble).toArray();
                var a = new double[7][7];
                for (int row = 0; row < 7; row++) {
                    System.arraycopy(values, 7 * row, a[row], 0, 7);
                }
                if (Arrays.stream(values).anyMatch(value -> !Double.isFinite(value)) || !symmetric(a)) {
                    System.out.println("rejected");
                    continue;
                }
                try {
                    var solver = new CholeskyDecomposition(new Array2DRowRealMatrix(a), 0.0, 1e-12).getSolver();
                    var b = new ArrayRealVector(Arrays.copyOfRange(values, 49, 56));
                    var x = new ArrayRealVector(Arrays.copyOfRange(values, 56, 63));
                    var theta = solver.solve(b);
                    var solution = solver.solve(x);
                    var output = new double[17];
                    System.arraycopy(theta.toArray(), 0, output, 0, 7);
                    System.arraycopy(solution.toArray(), 0, output, 7, 7);
                    output[14] = x.dotProduct(theta);
                    output[15] = Math.sqrt(x.dotProduct(solution));
                    output[16] = output[14] + output[15];
                    System.out.println(Arrays.stream(output).mapToObj(Double::toString).collect(Collectors.joining(",")));
                } catch (NonPositiveDefiniteMatrixException failure) {
                    System.out.println("rejected");
                }
            }
        }
    }

    private static boolean symmetric(double[][] matrix) {
        for (int row = 0; row < matrix.length; row++) {
            for (int col = 0; col < row; col++) {
                if (matrix[row][col] != matrix[col][row]) return false;
            }
        }
        return true;
    }
}
