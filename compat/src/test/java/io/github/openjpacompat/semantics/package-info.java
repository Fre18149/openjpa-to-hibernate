/** Global generator declared at package level (as rewritten from a package-level @SequenceGenerator). */
@GenericGenerator(name = "pkg-global", strategy = "io.github.openjpacompat.OpenJpaSequenceGenerator",
        parameters = @Parameter(name = "sequence", value = "GLOBAL_SEQ"))
package io.github.openjpacompat.semantics;

import org.hibernate.annotations.GenericGenerator;
import org.hibernate.annotations.Parameter;
