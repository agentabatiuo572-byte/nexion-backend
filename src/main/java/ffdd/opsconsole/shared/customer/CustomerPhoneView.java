package ffdd.opsconsole.shared.customer;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Selects the customer rows of this response. Each target is a path followed by its user ID field. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface CustomerPhoneView {
    String[] value();
    /** For the C1 detail map, only profile needs a mutable JSON tree. */
    boolean profileOnly() default false;
    boolean identity() default false;
    boolean maskOnly() default false;
    Search search() default Search.NONE;

    enum Search { NONE, CUSTOMER, KEYWORD }
}
