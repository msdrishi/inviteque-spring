-- Register eternal-covenant template with configured price (in paise: ₹2,499 = 249900 paise)
INSERT INTO templates (id, name, description, price, is_active) VALUES
('eternal-covenant', 'Eternal Covenant', 'A timeless Christian wedding invitation inspired by holy matrimony, cathedral elegance, and sacred vows of love and faith.', 249900, TRUE)
ON CONFLICT (id) DO UPDATE SET price = 249900, is_active = TRUE;

-- Also register underscore variation
INSERT INTO templates (id, name, description, price, is_active) VALUES
('eternal_covenant', 'Eternal Covenant', 'A timeless Christian wedding invitation inspired by holy matrimony, cathedral elegance, and sacred vows of love and faith.', 249900, TRUE)
ON CONFLICT (id) DO UPDATE SET price = 249900, is_active = TRUE;

