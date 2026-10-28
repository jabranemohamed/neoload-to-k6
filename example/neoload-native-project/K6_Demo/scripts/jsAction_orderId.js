// Action JavaScript NeoLoad : génère un identifiant de commande à partir du nom de la pizza.
var pizzaName = context.variableManager.getValue("pizzaName");
var orderId = "ORD-" + Date.now() + "-" + pizzaName.replace(/[^A-Za-z0-9]/g, "").substring(0, 8).toUpperCase();
context.variableManager.setValue("orderId", orderId);
logger.debug("orderId=" + orderId);
