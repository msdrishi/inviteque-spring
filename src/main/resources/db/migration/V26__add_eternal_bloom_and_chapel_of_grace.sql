-- Register the live-editor templates.
--
-- eternal-bloom:   ₹2,499 (249900 paise), RSVP is an optional +₹500 add-on.
-- chapel-of-grace: sold at one flat price of ₹2,999 with RSVP included. Its checkout always orders
--                  template + RSVP, and the payment API adds the ₹500 RSVP price itself, so the
--                  price stored here must be ₹2,499 (249900). Storing 299900 would charge ₹3,499.
INSERT INTO templates (id, name, description, price, is_active) VALUES
('eternal-bloom', 'Eternal Bloom', 'A fully customisable wedding invitation with a live phone editor, opening animations, colours and fonts.', 249900, TRUE),
('chapel-of-grace', 'Chapel of Grace', 'A Christian wedding invitation in blue watercolour stripes and pink lilies, with garden gates opening onto a painted chapel.', 249900, TRUE)
ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, description = EXCLUDED.description, price = EXCLUDED.price, is_active = TRUE;
